package com.example.core

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

/**
 * Pure Kotlin helpers for:
 * 1. Exact PnL delta & loss-streak accounting (prevents double-counting on outcome edits)
 * 2. Quarantine-based bad-tick filtering (no 2s polling bypass)
 * 3. Portable runtime state persistence (open shadow positions, alert dedup keys, rolling stats)
 * 4. CSV formula-injection neutralization
 */
data class OutcomeDelta(
    val pnlDeltaUsd: Double,
    val newAppliedPnlUsd: Double,
    val nextConsecutiveLosses: Int,
    val skippedZeroLot: Boolean
)

object OutcomeAccounting {
    fun computeDelta(
        previousStatus: SignalStatus?,
        previousAppliedPnlUsd: Double,
        newStatus: SignalStatus,
        newRealizedR: Double?,
        riskPctUsed: Double,
        suggestedLots: Double,
        entryEquityUsd: Double,
        currentConsecutiveLosses: Int
    ): OutcomeDelta {
        if (suggestedLots <= 0.0) {
            return OutcomeDelta(
                pnlDeltaUsd = -previousAppliedPnlUsd,
                newAppliedPnlUsd = 0.0,
                nextConsecutiveLosses = currentConsecutiveLosses,
                skippedZeroLot = true
            )
        }

        val isClosedWithPnl = newStatus == SignalStatus.WIN ||
            newStatus == SignalStatus.LOSS ||
            newStatus == SignalStatus.BREAKEVEN ||
            newStatus == SignalStatus.TIME_STOP

        val newAppliedPnl = if (isClosedWithPnl && newRealizedR != null && newRealizedR.isFinite()) {
            entryEquityUsd.coerceAtLeast(10.0) * (riskPctUsed.coerceAtLeast(0.0) / 100.0) * newRealizedR
        } else {
            0.0
        }

        val pnlDelta = newAppliedPnl - previousAppliedPnlUsd

        val wasLoss = previousStatus == SignalStatus.LOSS
        val nextConsec = when {
            newStatus == SignalStatus.LOSS && wasLoss -> currentConsecutiveLosses
            newStatus == SignalStatus.LOSS -> currentConsecutiveLosses + 1
            newStatus == SignalStatus.WIN -> 0
            wasLoss -> (currentConsecutiveLosses - 1).coerceAtLeast(0)
            else -> currentConsecutiveLosses
        }

        return OutcomeDelta(
            pnlDeltaUsd = pnlDelta,
            newAppliedPnlUsd = newAppliedPnl,
            nextConsecutiveLosses = nextConsec,
            skippedZeroLot = false
        )
    }
}

/**
 * Rejects isolated extreme spikes (> 4.5 × ATR_M5) regardless of polling interval.
 * A genuine macro breakout is accepted once the next quote confirms the new price band.
 */
class BadTickFilter {
    private var pendingSpike: LiveQuote? = null

    fun evaluate(fetched: LiveQuote, prev: LiveQuote?, atrM5: Double): Boolean {
        if (prev == null || atrM5 <= 0.5) {
            pendingSpike = null
            return true
        }
        val jump = abs(fetched.mid - prev.mid)
        if (jump <= atrM5 * 4.5) {
            pendingSpike = null
            return true
        }
        val pending = pendingSpike
        if (pending != null && abs(fetched.mid - pending.mid) <= atrM5 * 2.5) {
            // Second quote confirms genuine breakout level
            pendingSpike = null
            return true
        }
        pendingSpike = fetched
        return false
    }

    fun reset() {
        pendingSpike = null
    }
}

data class ShadowPositionRecord(
    val key: String,
    val dir: SignalDirection,
    val entry: Double,
    val sl: Double,
    val tp1: Double,
    val engines: Set<String> = emptySet(),
    val movedToBe: Boolean = false
)

data class PersistedRuntimeState(
    val activeShadows: List<ShadowPositionRecord> = emptyList(),
    val lastNotifiedConfluenceKey: String? = null,
    val lastConfluenceAlertAtMs: Long = 0L,
    val lastConfluenceAlertDir: SignalDirection? = null,
    val lastMilestoneTp1Key: String? = null,
    val lastMilestoneSlKey: String? = null,
    val lastMilestoneBeKey: String? = null,
    val rollingSpreads: List<Double> = emptyList(),
    val rangingZDrifts: List<Double> = emptyList(),
    val entryEquityMap: Map<String, Double> = emptyMap(),
    val appliedPnlMap: Map<String, Double> = emptyMap()
)

object RuntimeStateCodec {
    fun encode(state: PersistedRuntimeState): String {
        val root = JSONObject()
        val shadowsArr = JSONArray()
        state.activeShadows.take(3).forEach { s ->
            val obj = JSONObject()
                .put("key", s.key)
                .put("dir", s.dir.name)
                .put("entry", s.entry)
                .put("sl", s.sl)
                .put("tp1", s.tp1)
                .put("be", s.movedToBe)
                .put("engines", JSONArray(s.engines.toList()))
            shadowsArr.put(obj)
        }
        root.put("shadows", shadowsArr)
        root.put("lastConfKey", state.lastNotifiedConfluenceKey ?: "")
        root.put("lastConfAt", state.lastConfluenceAlertAtMs)
        root.put("lastConfDir", state.lastConfluenceAlertDir?.name ?: "")
        root.put("lastTp1Key", state.lastMilestoneTp1Key ?: "")
        root.put("lastSlKey", state.lastMilestoneSlKey ?: "")
        root.put("lastBeKey", state.lastMilestoneBeKey ?: "")
        root.put("spreads", JSONArray(state.rollingSpreads.takeLast(120)))
        root.put("zDrifts", JSONArray(state.rangingZDrifts.takeLast(120)))

        val eqObj = JSONObject()
        state.entryEquityMap.entries.toList().takeLast(200).forEach { (k, v) ->
            if (v.isFinite()) eqObj.put(k, v)
        }
        root.put("entryEq", eqObj)

        val pnlObj = JSONObject()
        state.appliedPnlMap.entries.toList().takeLast(200).forEach { (k, v) ->
            if (v.isFinite()) pnlObj.put(k, v)
        }
        root.put("appliedPnl", pnlObj)
        return root.toString()
    }

    fun decode(raw: String?): PersistedRuntimeState {
        if (raw.isNullOrBlank()) return PersistedRuntimeState()
        return runCatching {
            val root = JSONObject(raw)
            val shadows = ArrayList<ShadowPositionRecord>()
            val sArr = root.optJSONArray("shadows") ?: JSONArray()
            for (i in 0 until sArr.length()) {
                val o = sArr.optJSONObject(i) ?: continue
                val key = o.optString("key")
                if (key.isBlank()) continue
                val dir = if (o.optString("dir") == "SELL") SignalDirection.SELL else SignalDirection.BUY
                val eArr = o.optJSONArray("engines") ?: JSONArray()
                val engines = buildSet {
                    for (j in 0 until eArr.length()) {
                        val name = eArr.optString(j)
                        if (name.isNotBlank()) add(name)
                    }
                }
                val entry = o.optDouble("entry", Double.NaN)
                val sl = o.optDouble("sl", Double.NaN)
                val tp1 = o.optDouble("tp1", Double.NaN)
                if (entry.isFinite() && sl.isFinite() && tp1.isFinite()) {
                    shadows.add(ShadowPositionRecord(key, dir, entry, sl, tp1, engines, o.optBoolean("be", false)))
                }
            }

            fun readDoubles(key: String): List<Double> {
                val arr = root.optJSONArray(key) ?: return emptyList()
                val out = ArrayList<Double>(arr.length())
                for (i in 0 until arr.length()) {
                    val v = arr.optDouble(i, Double.NaN)
                    if (v.isFinite()) out.add(v)
                }
                return out.takeLast(120)
            }

            fun readDoubleMap(key: String): Map<String, Double> {
                val obj = root.optJSONObject(key) ?: return emptyMap()
                val map = LinkedHashMap<String, Double>()
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = obj.optDouble(k, Double.NaN)
                    if (v.isFinite()) map[k] = v
                }
                return map
            }

            val confDirRaw = root.optString("lastConfDir", "")
            val confDir = when (confDirRaw) {
                "BUY" -> SignalDirection.BUY
                "SELL" -> SignalDirection.SELL
                else -> null
            }

            PersistedRuntimeState(
                activeShadows = shadows.take(3),
                lastNotifiedConfluenceKey = root.optString("lastConfKey", "").ifBlank { null },
                lastConfluenceAlertAtMs = root.optLong("lastConfAt", 0L),
                lastConfluenceAlertDir = confDir,
                lastMilestoneTp1Key = root.optString("lastTp1Key", "").ifBlank { null },
                lastMilestoneSlKey = root.optString("lastSlKey", "").ifBlank { null },
                lastMilestoneBeKey = root.optString("lastBeKey", "").ifBlank { null },
                rollingSpreads = readDoubles("spreads"),
                rangingZDrifts = readDoubles("zDrifts"),
                entryEquityMap = readDoubleMap("entryEq"),
                appliedPnlMap = readDoubleMap("appliedPnl")
            )
        }.getOrDefault(PersistedRuntimeState())
    }
}

object CsvSanitizer {
    fun escape(raw: String): String {
        val clean = raw.replace("\r", " ").replace("\n", " ")
        val neutralized = if (clean.isNotEmpty() && clean[0] in charArrayOf('=', '+', '-', '@', '\t')) {
            "'$clean"
        } else {
            clean
        }
        return if (neutralized.contains(',') || neutralized.contains('"')) {
            "\"${neutralized.replace("\"", "\"\"")}\""
        } else {
            neutralized
        }
    }
}
