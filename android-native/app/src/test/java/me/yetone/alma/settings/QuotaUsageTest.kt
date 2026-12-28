package me.yetone.alma.settings

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.yetone.alma.networking.AlmaApi
import me.yetone.alma.networking.AppSettings
import me.yetone.alma.networking.Backend
import me.yetone.alma.networking.BackendSocket
import me.yetone.alma.networking.HttpResponse
import me.yetone.alma.relay.RelayResponseHead
import me.yetone.alma.relay.TunnelBody
import me.yetone.alma.support.JsonValue
import me.yetone.alma.support.KeyValue
import me.yetone.alma.support.PairingScoped
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Settings › Quota Left and Usage (port of QuotaUsageTests.swift). */
class QuotaUsageTest {
    private fun account(id: String, provider: String, vararg windows: Map<String, Any?>, more: Map<String, Any?> = emptyMap()) =
        mapOf("id" to id, "provider" to provider, "name" to provider, "windows" to windows.toList()) + more

    private fun window(name: String, used: Number, vararg more: Pair<String, Any?>) = mapOf("name" to name, "used" to used) + more

    private fun read(j: Map<String, Any?>): QuotaAccount = QuotaAccount.from(JsonValue.wrap(j))!!

    // Quota

    @Test fun loginsStandTogether() {
        val list = QuotaAccount.sorted(
            listOf(
                account("m1", "minimax"), account("x1", "openai"), account("c1", "claude"), account("a1", "agy-cli"),
                account("m2", "minimax"), account("c2", "claude-subscription"), account("c1", "claude"), mapOf("provider" to "no id"),
            ).mapNotNull { QuotaAccount.from(JsonValue.wrap(it)) },
        )
        assertEquals(listOf("c1", "c2", "x1", "a1", "m1", "m2"), list.map { it.id })
        assertEquals(listOf("claude", "claude", "codex", "agy", "minimax", "minimax"), list.map { it.vendor })
    }

    /** The desktop's own cases (quotaLeft in quota_glance.go). */
    @Test fun whatIsLeft() {
        // The tightest window counts, one model's own only by itself.
        assertEquals(36.0, read(account("a", "claude", window("5 hours", 20), window("7 days", 64), window("7 days · Fable", 97))).left!!, 1e-9)
        assertEquals(3.0, read(account("a", "claude", window("7 days · Fable", 97))).left!!, 1e-9)
        // Of groups, the one with the most left.
        assertEquals(
            70.0,
            read(account("a", "agy", window("5 hours", 100, "group" to "Gemini"), window("Weekly", 10, "group" to "Claude"), window("5 hours", 30, "group" to "Claude"))).left!!,
            1e-9,
        )
        // Words and no limit aren't shares; more than all used is none left.
        assertNull(read(account("a", "grok", window("Credits", 0, "text" to "12 left"), window("On-demand", 0, "unlimited" to true))).left)
        assertEquals(0.0, read(account("a", "grok", window("Month", 104))).left!!, 1e-9)
        assertTrue(QuotaAccount.isLow(10.4))
        assertFalse(QuotaAccount.isLow(10.6))
    }

    @Test fun glancePicksOneLoginPerVendorUnlessPinned() {
        val accounts = QuotaAccount.sorted(listOf(
            account("cash", "gateway", more = mapOf("balance" to "$3.20")),
            account("x", "openai", window("Weekly", 104)),
            account("c", "claude", window("5 hours", 1), window("7 days", 80)),
            account("work", "anthropic", window("Weekly", 42.5)),
            account("tie", "claude", window("Weekly", 42.5)),
            account("words", "grok", window("Credit", 0, "text" to "12 left")),
        ).map(::read))
        val auto = QuotaAccount.glance(accounts, emptySet())
        assertEquals(listOf("work", "x"), auto.map { it.id })
        assertEquals(listOf("58%", "0%"), auto.map { it.glanceFigure })
        assertEquals(auto, QuotaAccount.glance(accounts, setOf("missing", "words")))
        val pinned = QuotaAccount.glance(accounts, setOf("work", "c", "cash", "missing"))
        assertEquals(listOf("c", "work", "cash"), pinned.map { it.id })
        assertEquals(listOf("20%", "58%", "$3.20"), pinned.map { it.glanceFigure })
        assertTrue(QuotaAccount.glance(emptyList(), setOf("c")).isEmpty())
    }

    private class Memory : KeyValue {
        private val data = mutableMapOf<String, String>()
        override fun get(key: String) = data[key]
        override fun set(key: String, value: String?) { if (value == null) data.remove(key) else data[key] = value }
        override fun contains(key: String) = data.containsKey(key)
    }

    @Test fun quotaSwitchesAndPinsSurviveRelaunchAndStayScoped() {
        val prefs = Memory()
        val display = QuotaDisplay(prefs)
        val settings = AppSettings.from(null)
        val chats = QuotaDisplay.Home.Chats
        val herdr = QuotaDisplay.Home.Herdr
        assertTrue(display.shows(chats, settings))
        assertTrue(display.shows(herdr, settings))
        display.show(chats, false)
        assertFalse(display.shows(chats, settings))
        assertTrue(display.shows(herdr, settings))
        display.model("a").togglePin("id")
        assertTrue(display.model("b").pins.isEmpty())
        val again = QuotaDisplay(prefs)
        assertFalse(again.chats)
        assertEquals(setOf("id"), again.model("a").pins)
        again.show(chats, true)
        again.show(herdr, false)
        val hidden = settings.copy(hiddenFeatures = Feature.setting(Feature.Quota, false, listOf("boards")))
        assertFalse(again.shows(chats, hidden))
        assertFalse(again.shows(herdr, hidden))
        val shown = hidden.copy(hiddenFeatures = Feature.setting(Feature.Quota, true, hidden.hiddenFeatures))
        assertTrue(again.shows(chats, shown))
        assertFalse(again.shows(herdr, shown))
        again.model("a").togglePin("id")
        assertTrue(QuotaDisplay(prefs).model("a").pins.isEmpty())
        assertTrue(PairingScoped.QUOTA_PINS in PairingScoped.keys)
    }

    @Test fun homeAndPageShareFiguresAndOnlyRefreshOnRequest() = runBlocking {
        val a = account("c", "claude", window("5 hours", 80))
        val b = StatsBackend(mapOf("accounts" to listOf(a)), mapOf("accounts" to emptyList<Any>()))
        val api = AlmaApi(b)
        val display = QuotaDisplay(Memory())
        val store = display.model("a")
        assertTrue(store.glance.isEmpty())
        val first = launch { store.follow { api } }
        val second = launch { display.model("a").follow { api } }
        try {
            repeat(100) { if (store.state == FigureState.Loading) delay(10) }
            assertEquals(listOf("GET /api/quotas"), b.asked)
            assertEquals("20%", store.glance.single().glanceFigure)
            assertTrue(display.model("b").glance.isEmpty())
            store.load(api, refresh = true)
            assertTrue(store.glance.isEmpty())
            assertEquals("POST /api/quotas/refresh", b.asked.last())
        } finally {
            first.cancel()
            second.cancel()
        }
    }

    @Test fun slowHomeReadCannotUndoManualRefresh() = runBlocking {
        val stale = account("c", "claude", window("Weekly", 94))
        val fresh = account("c", "claude", window("Weekly", 2))
        val gate = CompletableDeferred<Unit>()
        val backend = StatsBackend(mapOf("accounts" to listOf(stale)), mapOf("accounts" to listOf(fresh)), holdRead = gate)
        val api = AlmaApi(backend)
        val store = QuotaStore()
        val read = launch(start = CoroutineStart.UNDISPATCHED) { store.load(api) }
        store.load(api, refresh = true)
        gate.complete(Unit)
        read.join()
        assertEquals(listOf("GET /api/quotas", "POST /api/quotas/refresh"), backend.asked)
        assertEquals("98%", store.glance.single().glanceFigure)
    }

    @Test fun windowsReadTheirNamesAndFigures() {
        val a = read(
            account(
                "a", "agy",
                window("5 hours", 12.6, "group" to "Gemini", "resetsAt" to "2026-12-28T09:30:00Z"),
                window("Weekly", 0, "group" to "Claude", "resetsAt" to "2027-01-02T09:30:00.250Z"),
                window("7 days · Fable", 50, "group" to "Gemini", "display" to "7.48 / 50"),
                window("Credits", 0, "text" to "12 left"),
                more = mapOf("account" to "me@example.com", "label" to "Work", "plan" to "Pro"),
            ),
        )
        assertEquals("Work", a.login)
        assertEquals(listOf("Gemini", "Gemini", "Claude", ""), a.windows.map { it.group }) // a group's side by side
        assertEquals(listOf("87%", "7.48 / 50", "100%", "12 left"), a.windows.map { it.figure })
        assertEquals(listOf("5-hour", "7-day · Fable", "Weekly", "Credits"), a.windows.map { it.title })
        val now = Instant.parse("2026-12-28T08:00:00Z")
        val clock = DateTimeFormatter.ofPattern("H:mm", Locale.US)
        val day = DateTimeFormatter.ofPattern("MMM d", Locale.US)
        val at = clock.format(Instant.parse("2026-12-28T09:30:00Z").atZone(ZoneId.systemDefault()))
        assertEquals("resets $at", a.windows[0].reset(now, clock, day))
        assertTrue(a.windows[2].reset(now, clock, day)!!.startsWith("resets Jan "))
        assertNull(a.windows[0].reset(now.plusSeconds(7200), clock, day)) // over already
        assertNull(a.windows[1].reset(now, clock, day))
    }

    @Test fun quotaAsksAgainWhilePendingAndKeepsWhatItKnows() = runBlocking {
        val one = account("c1", "claude", window("5 hours", 20))
        val two = account("x1", "codex", window("7 days", 20))
        val b = StatsBackend(mapOf("accounts" to listOf(one), "pending" to true), mapOf("accounts" to listOf(one, two)))
        val api = AlmaApi(b)
        val s = QuotaStore(every = 10)
        s.load(api)
        assertEquals(listOf("c1"), s.accounts.map { it.id })
        assertTrue(s.pending)
        val follow = launch { s.follow { api } }
        repeat(200) { if (s.pending) delay(10) }
        follow.cancel()
        assertEquals(listOf("c1", "x1"), s.accounts.map { it.id })

        s.load(api, refresh = true)
        assertEquals("POST /api/quotas/refresh", b.asked.last())
        b.status = 500
        s.load(api)
        assertEquals(FigureState.Ready, s.state)
        assertEquals(2, s.accounts.size)

        val old = QuotaStore()
        b.status = 404
        old.load(api)
        assertEquals(FigureState.Old, old.state)
    }

    // Usage

    private fun stats(days: List<Triple<String, Number, Number>> = emptyList(), cost: Double = 0.0, tokens: Double = 0.0, more: Map<String, Any?> = emptyMap()) =
        mapOf(
            "summary" to mapOf("totalCost" to cost, "totalTokens" to tokens, "messageCount" to if (tokens > 0) 128 else 0),
            "byDate" to days.map { (d, t, c) -> mapOf("date" to d, "totalTokens" to t, "cost" to c) },
        ) + more

    private fun usage(vararg days: Triple<String, Number, Number>) = UsageStats.from(JsonValue.wrap(stats(days.toList())))!!

    @Test fun barsHaveNoHoles() {
        val s = usage(Triple("2026-12-24", 10, 1), Triple("2026-12-27", 30, 2))
        val today = LocalDate.parse("2026-12-28")
        val week = s.bars(UsagePeriod.Week, today)
        assertEquals((21..28).map { "2026-12-$it" }, week.map { it.id })
        assertEquals(listOf(0.0, 0.0, 0.0, 10.0, 0.0, 0.0, 30.0, 0.0), week.map { it.tokens })
        assertEquals(28, s.bars(UsagePeriod.Month, today).size)
        assertEquals(27, s.bars(UsagePeriod.Month, LocalDate.parse("2026-12-26")).size) // the computer is a day ahead
        assertTrue(s.bars(UsagePeriod.Day, today).isEmpty())
    }

    @Test fun longPeriodsCountMonths() {
        val s = usage(Triple("2025-11-30", 5, 1), Triple("2026-02-01", 10, 1), Triple("2026-02-28", 20, 2), Triple("2026-03-08", 1, 0))
        val today = LocalDate.parse("2026-04-02")
        val all = s.bars(UsagePeriod.All, today)
        assertEquals(listOf("2025-11", "2025-12", "2026-01", "2026-02", "2026-03", "2026-04"), all.map { it.id })
        assertEquals(UsageStats.Bar("2026-02", tokens = 30.0, cost = 3.0), all[3])
        val year = usage(Triple("2026-02-01", 10, 1)).bars(UsagePeriod.Year, today)
        assertEquals(listOf("2026-01", "2026-02", "2026-03", "2026-04"), year.map { it.id })
    }

    @Test fun figuresAreShort() {
        assertEquals(listOf("0", "999", "1.5K", "2.35M", "3.21B"), listOf(0.0, 999.0, 1500.0, 2_345_678.0, 3_210_000_000.0).map(UsageStats::tokens))
        assertEquals(listOf("$0", "<$0.01", "$0.50", "$12.35", "$1,234.50"), listOf(0.0, 0.004, 0.5, 12.346, 1234.5).map(UsageStats::money))
    }

    @Test fun aFingerReadsTheBarUnderIt() {
        assertEquals(listOf(0, 0, 4, 9, 9), listOf(-20f, 5f, 49f, 99f, 140f).map { barAt(it, 100, 10) })
        assertEquals(0, barAt(5f, 0, 10))
    }

    @Test fun usageWaitsForThePrices() = runBlocking {
        val b = StatsBackend(stats(tokens = 10.0, more = mapOf("pricingReady" to false)), stats(cost = 2.0, tokens = 10.0))
        val s = UsageStore(every = 5)
        s.load(UsagePeriod.Month, AlmaApi(b))
        assertEquals(List(2) { "GET /api/usage/stats?period=month" }, b.asked)
        assertEquals(2.0, s.stats!!.cost, 1e-9)
        assertFalse(s.stats!!.pricesPending)
        // Known figures stay when the computer can't be asked; another
        // period's aren't shown in place of the one picked.
        b.status = 500
        s.load(UsagePeriod.Month, AlmaApi(b))
        assertEquals(FigureState.Ready, s.state)
        s.load(UsagePeriod.Year, AlmaApi(b))
        assertNotEquals(FigureState.Ready, s.state)
    }
}

/** Hands its answers out in turn; the last one stays. */
private class StatsBackend(vararg answers: Map<String, Any?>, private val holdRead: CompletableDeferred<Unit>? = null) : Backend {
    private var left = answers.toList()
    val asked = CopyOnWriteArrayList<String>()
    @Volatile var status = 200
    override val displayName = "test"
    override val isEncrypted = false

    override suspend fun request(method: String, path: String, headers: Map<String, String>, body: ByteArray?): HttpResponse {
        asked += "$method $path"
        val a = left.first()
        if (left.size > 1) left = left.drop(1)
        if (method == "GET") holdRead?.await()
        return HttpResponse(status, emptyMap(), JsonValue.wrap(if (status == 200) a else mapOf("error" to "no")).encoded())
    }

    override suspend fun stream(method: String, path: String, headers: Map<String, String>, body: ByteArray?): Pair<RelayResponseHead, TunnelBody> = error("no")
    override suspend fun socket(path: String): BackendSocket = error("no")
    override suspend fun shutdown() {}
}
