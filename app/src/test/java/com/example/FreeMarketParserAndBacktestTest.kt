package com.example

import com.example.core.BacktestEngine
import com.example.core.Candle
import com.example.core.FeedSource
import com.example.data.FreeMarketClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.sin

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class FreeMarketParserAndBacktestTest {

    @Test
    fun parseSwissquoteBbo_prefersPrimeAndRejectsInvalid() {
        val client = FreeMarketClient()
        val validJson = """
            [
              {
                "ts": 1766400000000,
                "spreadProfilePrices": [
                  {"spreadProfile": "standard", "bid": 3604.10, "ask": 3604.60},
                  {"spreadProfile": "prime", "bid": 3604.25, "ask": 3604.50}
                ]
              }
            ]
        """.trimIndent()

        val parsed = client.parseSwissquoteBbo(validJson, latencyMs = 42L)
        assertNotNull(parsed)
        parsed!!
        assertEquals(FeedSource.SWISSQUOTE_BBO, parsed.source)
        assertEquals("prime", parsed.spreadProfile)
        assertEquals(3604.25, parsed.bid, 1e-6)
        assertEquals(3604.50, parsed.ask, 1e-6)
        assertEquals(0.25, parsed.spreadPrice, 1e-6)
        assertFalse(parsed.isEstimatedSpread)

        val invalidJson = """[{"ts": 1, "spreadProfilePrices": [{"spreadProfile": "prime", "bid": 50.0, "ask": 40.0}]}]"""
        assertNull(client.parseSwissquoteBbo(invalidJson, latencyMs = 20L))
    }

    @Test
    fun parseGoldApi_appliesEstimatedSpreadFallback() {
        val client = FreeMarketClient()
        val json = """{"price": 3605.00, "updatedAt": "2026-12-23T08:00:00Z"}"""
        val q = client.parseGoldApi(json, latencyMs = 55L, fallbackSpread = 0.40)
        assertNotNull(q)
        q!!
        assertEquals(FeedSource.GOLD_API, q.source)
        assertEquals(3604.80, q.bid, 1e-6)
        assertEquals(3605.20, q.ask, 1e-6)
        assertEquals(0.40, q.spreadPrice, 1e-6)
        assertTrue(q.isEstimatedSpread)
    }

    @Test
    fun parseYahooCandles_skipsNullsDeduplicatesAndSortsAscending() {
        val client = FreeMarketClient()
        val json = """
            {
              "chart": {
                "result": [
                  {
                    "timestamp": [1766401800, 1766400900, 1766400900, 1766402700],
                    "indicators": {
                      "quote": [
                        {
                          "open": [3601.0, 3600.0, 3600.0, null],
                          "high": [3603.0, 3602.0, 3602.0, 3605.0],
                          "low": [3600.5, 3599.5, 3599.5, 3601.0],
                          "close": [3602.5, 3601.0, 3601.0, 3604.0],
                          "volume": [150.0, 100.0, 100.0, 200.0]
                        }
                      ]
                    }
                  }
                ]
              }
            }
        """.trimIndent()

        val candles = client.parseYahooCandles(json)
        assertEquals(2, candles.size)
        assertEquals(1766400900L * 1000L, candles[0].timestampMs)
        assertEquals(1766401800L * 1000L, candles[1].timestampMs)
        assertEquals(3601.0, candles[0].close, 1e-6)
    }

    @Test
    fun backtestEngine_runsFull60DayScaleWithTwoPointerH1AndSpectraSummary() {
        val baseTs = 1_760_000_000_000L
        val m15 = ArrayList<Candle>(1450)
        var p = 3550.0
        for (i in 0 until 1450) {
            val drift = if ((i / 48) % 2 == 0) 0.55 else -0.45
            val wave = sin(i * 0.45) * 1.4
            val o = p
            val c = p + drift + wave
            m15.add(
                Candle(
                    timestampMs = baseTs + i * 900_000L,
                    open = o,
                    high = maxOf(o, c) + 1.2,
                    low = minOf(o, c) - 1.1,
                    close = c,
                    volume = 120.0 + (i % 16) * 8.0
                )
            )
            p = c
        }
        val h1 = ArrayList<Candle>(400)
        var hp = 3545.0
        for (i in 0 until 400) {
            val o = hp
            val c = hp + if ((i / 12) % 2 == 0) 1.5 else -1.2
            h1.add(
                Candle(
                    timestampMs = baseTs + i * 3_600_000L,
                    open = o,
                    high = maxOf(o, c) + 2.5,
                    low = minOf(o, c) - 2.3,
                    close = c,
                    volume = 480.0 + (i % 10) * 20.0
                )
            )
            hp = c
        }

        val report = BacktestEngine.run(
            candlesM15 = m15,
            candlesH1 = h1,
            spreadUsd = 0.25,
            slippageUsd = 0.20,
            commissionPerOzUsd = 0.07
        )

        assertEquals(4, report.rows.size)
        assertEquals(1397, report.barsTested)
        assertTrue(report.spectraSummary.startsWith("SPECTRA-Z V1"))
        assertTrue(report.walkForwardSummary.contains("IS "))
        assertTrue(report.walkForwardSummary.contains("OOS "))
        report.rows.forEach { row ->
            assertFalse(row.totalNetR.isNaN())
            assertFalse(row.profitFactor.isNaN())
            assertTrue(row.maxDrawdownR >= 0.0)
        }
    }
}
