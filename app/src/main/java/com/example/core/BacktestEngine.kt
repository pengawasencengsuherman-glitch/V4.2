package com.example.core

import androidx.compose.runtime.Immutable
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

@Immutable
data class BacktestRow(
    val engineName: String,
    val totalTrades: Int,
    val wins: Int,
    val losses: Int,
    val winRatePct: Double,
    val profitFactor: Double,
    val totalNetR: Double,
    val maxDrawdownR: Double,
    val beProtectedNetR: Double = totalNetR
) {
    val isHealthy: Boolean
        get() = totalTrades >= 5 && profitFactor >= 1.15 && winRatePct >= 40.0
}

@Immutable
data class BacktestReport(
    val barsTested: Int,
    val costDragPerTradeR: Double,
    val rows: List<BacktestRow>,
    val note: String,
    val walkForwardSummary: String = "",
    val bestHoursWib: String = "—",
    val worstHoursWib: String = "—",
    val spectraSummary: String = ""
)

/**
 * Free, zero-API-key, conservative on-device walk-forward historical backtester.
 * - Supports up to 1,400 real M15 bars (from cached 60-day Yahoo GC=F warmup vault)
 * - Zero lookahead on BOTH M15 and H1 (H1 bars included only after full H1 close)
 * - Conservative same-bar tie-breaker (SL hit first when both SL & TP touch same bar)
 * - Compares raw SL-first exit vs Dynamic +1.0R -> Breakeven protected exit
 * - Splits Konsensus into In-Sample (60%) vs Out-of-Sample (40%) walk-forward check
 */
object BacktestEngine {

    private const val M15_MS = 15L * 60_000L
    private const val H1_MS = 60L * 60_000L

    fun run(
        candlesM15: List<Candle>,
        candlesH1: List<Candle>,
        spreadUsd: Double = 0.25,
        slippageUsd: Double = 0.20,
        commissionPerOzUsd: Double = 0.07,
        maxBarsToHold: Int = 24
    ): BacktestReport {
        val sortedM15 = candlesM15.sortedBy { it.timestampMs }.distinctBy { it.timestampMs }
        if (sortedM15.size < 65) {
            return BacktestReport(
                barsTested = sortedM15.size,
                costDragPerTradeR = 0.0,
                rows = emptyList(),
                note = "Data historis M15 belum cukup (minimal 65 bar). Segarkan feed terlebih dahulu."
            )
        }

        val totalCostUsd = max(0.10, spreadUsd + slippageUsd + commissionPerOzUsd)
        val startIdx = max(45, sortedM15.size - 1400)
        val endIdx = sortedM15.size - 3
        val splitIdx = startIdx + ((endIdx - startIdx) * 60) / 100

        val apexStats = TradeAccumulator("APEX-Q V1")
        val stratStats = TradeAccumulator("STRAT-X V1")
        val pulseStats = TradeAccumulator("PULSE-V V1")
        val spectraStats = TradeAccumulator("SPECTRA-Z V1")
        val vortexStats = TradeAccumulator("VORTEX-M V1")
        val chronoStats = TradeAccumulator("CHRONO-F V1")
        val consStats = TradeAccumulator("Konsensus ≥2/6")

        val sortedH1 = candlesH1.sortedBy { it.timestampMs }.distinctBy { it.timestampMs }
        var h1EndIdx = 0

        var isNetR = 0.0
        var isTrades = 0
        var oosNetR = 0.0
        var oosTrades = 0
        val hourPnlMap = HashMap<Int, Pair<Int, Double>>()
        val wibCal = Calendar.getInstance(TimeZone.getTimeZone("Asia/Jakarta"))

        var avgCostDragSum = 0.0
        var avgCostDragCount = 0

        for (i in startIdx until endIdx) {
            val m15Slice = sortedM15.subList(max(0, i - 70), i + 1)
            val bar = sortedM15[i]
            val m15CloseMs = bar.timestampMs + M15_MS
            // Strict zero-lookahead O(N+M) pointer: include only H1 bars already closed at m15CloseMs
            while (h1EndIdx < sortedH1.size && sortedH1[h1EndIdx].timestampMs + H1_MS <= m15CloseMs) {
                h1EndIdx++
            }
            val h1Slice = if (h1EndIdx > 0) sortedH1.subList(max(0, h1EndIdx - 60), h1EndIdx) else emptyList()
            val futureBars = sortedM15.subList(i + 1, min(sortedM15.size, i + 1 + maxBarsToHold))
            if (futureBars.size < 3) break

            val extraCostPerOz = slippageUsd + commissionPerOzUsd
            val utcCal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { timeInMillis = bar.timestampMs }
            val utcHour = utcCal.get(Calendar.HOUR_OF_DAY)
            val isRolloverWindow = utcHour in 21..22
            val barSpreadUsd = if (isRolloverWindow) spreadUsd * 1.8 else spreadUsd
            val barTotalCostUsd = max(0.10, barSpreadUsd + extraCostPerOz)

            val quote = LiveQuote(
                bid = bar.close - barSpreadUsd / 2.0,
                ask = bar.close + barSpreadUsd / 2.0,
                mid = bar.close,
                spreadPrice = barSpreadUsd,
                quoteTimestampMs = bar.timestampMs,
                receivedAtMs = bar.timestampMs,
                source = FeedSource.CACHE
            )

            val apex = ApexQuantEngine.evaluate(bar.timestampMs, quote, m15Slice, h1Slice, extraCostPerOz)
            val strat = StratStructEngine.evaluate(bar.timestampMs, quote, m15Slice, h1Slice, extraCostPerOz)
            val pulse = PulseVolEngine.evaluate(bar.timestampMs, quote, m15Slice, h1Slice, extraCostPerOz)
            val spectra = SpectraQuantEngine.evaluate(bar.timestampMs, quote, m15Slice, h1Slice, extraCostPerOzUsd = extraCostPerOz)
            val vortex = VortexMicroEngine.evaluate(bar.timestampMs, quote, m15Slice, extraCostPerOz)
            val chrono = ChronoFixEngine.evaluate(bar.timestampMs, quote, m15Slice, extraCostPerOzUsd = extraCostPerOz)

            if (apex != null && apex.isActionable && i > apexStats.busyUntilIdx) {
                val r = simulateTrade(apex.direction, apex.entryPrice, apex.stopLoss, apex.tp1Price, barTotalCostUsd, futureBars, false)
                val rBe = simulateTrade(apex.direction, apex.entryPrice, apex.stopLoss, apex.tp1Price, barTotalCostUsd, futureBars, true)
                apexStats.record(r.first, rBe.first, i + r.second)
                avgCostDragSum += r.third
                avgCostDragCount++
            }
            if (strat != null && strat.isActionable && i > stratStats.busyUntilIdx) {
                val r = simulateTrade(strat.direction, strat.entryPrice, strat.stopLoss, strat.tp1Price, barTotalCostUsd, futureBars, false)
                val rBe = simulateTrade(strat.direction, strat.entryPrice, strat.stopLoss, strat.tp1Price, barTotalCostUsd, futureBars, true)
                stratStats.record(r.first, rBe.first, i + r.second)
                avgCostDragSum += r.third
                avgCostDragCount++
            }
            if (pulse != null && pulse.isActionable && i > pulseStats.busyUntilIdx) {
                val r = simulateTrade(pulse.direction, pulse.entryPrice, pulse.stopLoss, pulse.tp1Price, barTotalCostUsd, futureBars, false)
                val rBe = simulateTrade(pulse.direction, pulse.entryPrice, pulse.stopLoss, pulse.tp1Price, barTotalCostUsd, futureBars, true)
                pulseStats.record(r.first, rBe.first, i + r.second)
                avgCostDragSum += r.third
                avgCostDragCount++
            }
            if (spectra != null && spectra.isActionable && i > spectraStats.busyUntilIdx) {
                val r = simulateTrade(spectra.direction, spectra.entryPrice, spectra.stopLoss, spectra.tp1Price, barTotalCostUsd, futureBars, false)
                val rBe = simulateTrade(spectra.direction, spectra.entryPrice, spectra.stopLoss, spectra.tp1Price, barTotalCostUsd, futureBars, true)
                spectraStats.record(r.first, rBe.first, i + r.second)
                avgCostDragSum += r.third
                avgCostDragCount++
            }
            if (vortex != null && vortex.isActionable && i > vortexStats.busyUntilIdx) {
                val r = simulateTrade(vortex.direction, vortex.entryPrice, vortex.stopLoss, vortex.tp1Price, barTotalCostUsd, futureBars, false)
                val rBe = simulateTrade(vortex.direction, vortex.entryPrice, vortex.stopLoss, vortex.tp1Price, barTotalCostUsd, futureBars, true)
                vortexStats.record(r.first, rBe.first, i + r.second)
                avgCostDragSum += r.third
                avgCostDragCount++
            }
            if (chrono != null && chrono.isActionable && i > chronoStats.busyUntilIdx) {
                val r = simulateTrade(chrono.direction, chrono.entryPrice, chrono.stopLoss, chrono.tp1Price, barTotalCostUsd, futureBars, false)
                val rBe = simulateTrade(chrono.direction, chrono.entryPrice, chrono.stopLoss, chrono.tp1Price, barTotalCostUsd, futureBars, true)
                chronoStats.record(r.first, rBe.first, i + r.second)
                avgCostDragSum += r.third
                avgCostDragCount++
            }

            if (i > consStats.busyUntilIdx) {
                val activeDirs = listOfNotNull(
                    apex?.takeIf { it.isActionable }?.direction,
                    strat?.takeIf { it.isActionable }?.direction,
                    pulse?.takeIf { it.isActionable }?.direction,
                    spectra?.takeIf { it.isActionable }?.direction,
                    vortex?.takeIf { it.isActionable }?.direction,
                    chrono?.takeIf { it.isActionable }?.direction
                )
                val buys = activeDirs.count { it == ApexDirection.BUY }
                val sells = activeDirs.count { it == ApexDirection.SELL }
                val dir = when {
                    buys >= 2 && sells == 0 -> ApexDirection.BUY
                    sells >= 2 && buys == 0 -> ApexDirection.SELL
                    else -> null
                }
                if (dir != null) {
                    val ref = when {
                        apex?.isActionable == true && apex.direction == dir -> Triple(apex.entryPrice, apex.stopLoss, apex.tp1Price)
                        strat?.isActionable == true && strat.direction == dir -> Triple(strat.entryPrice, strat.stopLoss, strat.tp1Price)
                        pulse?.isActionable == true && pulse.direction == dir -> Triple(pulse.entryPrice, pulse.stopLoss, pulse.tp1Price)
                        spectra?.isActionable == true && spectra.direction == dir -> Triple(spectra.entryPrice, spectra.stopLoss, spectra.tp1Price)
                        vortex?.isActionable == true && vortex.direction == dir -> Triple(vortex.entryPrice, vortex.stopLoss, vortex.tp1Price)
                        chrono?.isActionable == true && chrono.direction == dir -> Triple(chrono.entryPrice, chrono.stopLoss, chrono.tp1Price)
                        else -> null
                    }
                    if (ref != null) {
                        val r = simulateTrade(dir, ref.first, ref.second, ref.third, barTotalCostUsd, futureBars, false)
                        val rBe = simulateTrade(dir, ref.first, ref.second, ref.third, barTotalCostUsd, futureBars, true)
                        consStats.record(r.first, rBe.first, i + r.second)
                        if (i < splitIdx) {
                            isTrades++
                            isNetR += r.first
                        } else {
                            oosTrades++
                            oosNetR += r.first
                        }
                        wibCal.timeInMillis = bar.timestampMs
                        val h = wibCal.get(Calendar.HOUR_OF_DAY)
                        val prev = hourPnlMap[h] ?: (0 to 0.0)
                        hourPnlMap[h] = (prev.first + 1) to (prev.second + r.first)
                    }
                }
            }
        }

        val rows = listOf(
            apexStats.toRow(),
            stratStats.toRow(),
            pulseStats.toRow(),
            spectraStats.toRow(),
            vortexStats.toRow(),
            chronoStats.toRow(),
            consStats.toRow()
        )
        val avgCostR = if (avgCostDragCount > 0) avgCostDragSum / avgCostDragCount else 0.08
        val barsTested = endIdx - startIdx

        val wfSummary = String.format(
            Locale.US,
            "Walk-Forward Konsensus: IS %+.2fR (%dt) · OOS %+.2fR (%dt)",
            isNetR, isTrades, oosNetR, oosTrades
        )

        val validHours = hourPnlMap.entries.filter { it.value.first >= 2 }
        val bestHours = validHours.sortedByDescending { it.value.second }.take(3)
            .filter { it.value.second > 0.0 }
            .joinToString(", ") { String.format(Locale.US, "%02d:00 (%+.1fR)", it.key, it.value.second) }
            .ifBlank { "Belum cukup sampel" }
        val worstHours = validHours.sortedBy { it.value.second }.take(3)
            .filter { it.value.second < 0.0 }
            .joinToString(", ") { String.format(Locale.US, "%02d:00 (%+.1fR)", it.key, it.value.second) }
            .ifBlank { "Belum ada jam negatif" }

        val sp = spectraStats.toRow()
        val spSummary = String.format(
            Locale.US,
            "SPECTRA-Z V1 (fallback M15): %dt (%dW/%dL) · WR %.0f%% · PF %.2f · Net %+.2fR (BE %+.2fR)",
            sp.totalTrades, sp.wins, sp.losses, sp.winRatePct, sp.profitFactor, sp.totalNetR, sp.beProtectedNetR
        )

        return BacktestReport(
            barsTested = barsTested,
            costDragPerTradeR = avgCostR,
            rows = rows,
            note = String.format(
                Locale.US,
                "Uji konservatif %d bar M15 bebas lookahead H1 (SL duluan, spread 1.8× saat rollover UTC 21–22, biaya dasar $%.2f/oz). Konsensus ≥2/6 mencakup APEX-Q, STRAT-X, PULSE-V, SPECTRA-Z, VORTEX-M & CHRONO-F. (RELVAL-G & MACRO-X khusus live karena butuh feed lintas aset real-time.)",
                barsTested, totalCostUsd
            ),
            walkForwardSummary = wfSummary,
            bestHoursWib = bestHours,
            worstHoursWib = worstHours,
            spectraSummary = spSummary
        )
    }

    /** Returns Triple(netR, barsHeld, costDragR). */
    private fun simulateTrade(
        dir: ApexDirection,
        entry: Double,
        sl: Double,
        tp1: Double,
        totalCostUsd: Double,
        futureBars: List<Candle>,
        enableBeAtOneR: Boolean
    ): Triple<Double, Int, Double> {
        val slDist = abs(entry - sl).coerceAtLeast(0.5)
        val tpDist = abs(tp1 - entry).coerceAtLeast(0.5)
        val rewardR = tpDist / slDist
        val costR = (totalCostUsd / slDist).coerceIn(0.0, 0.5)
        var currentSl = sl
        var movedToBe = false

        for (idx in futureBars.indices) {
            val b = futureBars[idx]
            val hitSl = if (dir == ApexDirection.BUY) b.low <= currentSl else b.high >= currentSl
            val hitTp = if (dir == ApexDirection.BUY) b.high >= tp1 else b.low <= tp1
            if (hitSl) {
                return if (movedToBe) Triple(-costR, idx + 1, costR)
                else Triple(-(1.0 + costR), idx + 1, costR)
            }
            if (hitTp) return Triple(rewardR - costR, idx + 1, costR)
            if (enableBeAtOneR && !movedToBe) {
                val oneRPrice = if (dir == ApexDirection.BUY) entry + slDist else entry - slDist
                val hitOneR = if (dir == ApexDirection.BUY) b.high >= oneRPrice else b.low <= oneRPrice
                if (hitOneR) {
                    movedToBe = true
                    currentSl = entry
                }
            }
        }
        val lastClose = futureBars.last().close
        val rawPnl = if (dir == ApexDirection.BUY) lastClose - entry else entry - lastClose
        val exitR = (rawPnl / slDist) - costR
        return Triple(exitR.coerceIn(-1.2, 2.5), futureBars.size, costR)
    }

    private class TradeAccumulator(val name: String) {
        var busyUntilIdx: Int = -1
        private var trades = 0
        private var wins = 0
        private var losses = 0
        private var sumWinR = 0.0
        private var sumLossR = 0.0
        private var equityR = 0.0
        private var beEquityR = 0.0
        private var peakR = 0.0
        private var maxDdR = 0.0

        fun record(netR: Double, beNetR: Double, closeIdx: Int) {
            trades++
            busyUntilIdx = closeIdx
            if (netR > 0.0) {
                wins++
                sumWinR += netR
            } else {
                losses++
                sumLossR += abs(netR)
            }
            equityR += netR
            beEquityR += beNetR
            if (equityR > peakR) peakR = equityR
            val dd = peakR - equityR
            if (dd > maxDdR) maxDdR = dd
        }

        fun toRow(): BacktestRow {
            val wr = if (trades > 0) (wins.toDouble() / trades) * 100.0 else 0.0
            val pf = when {
                sumLossR > 1e-6 -> sumWinR / sumLossR
                sumWinR > 0.0 -> 9.99
                else -> 0.0
            }
            return BacktestRow(
                engineName = name,
                totalTrades = trades,
                wins = wins,
                losses = losses,
                winRatePct = wr,
                profitFactor = pf,
                totalNetR = equityR,
                maxDrawdownR = maxDdR,
                beProtectedNetR = beEquityR
            )
        }
    }
}