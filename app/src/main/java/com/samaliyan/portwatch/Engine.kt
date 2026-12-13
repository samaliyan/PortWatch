package com.samaliyan.portwatch

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Work that must outlive a screen (checks, downloads): not cancelled by rotation or navigation. */
object AppScope : CoroutineScope by CoroutineScope(SupervisorJob() + Dispatchers.Default)

/** Runs checks, records state changes and sends alerts. Used by the UI and the service. */
object Engine {
    private val mutex = Mutex()

    /** Blocking checks run here. Not a child of the round, so a stuck check can be abandoned. */
    private val probes = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** How many requested checks are pending per server; [Live.checking] shows the ids. */
    private val pending = HashMap<String, Int>()

    private fun mark(ids: Set<String>, delta: Int) = synchronized(pending) {
        ids.forEach { id ->
            val n = (pending[id] ?: 0) + delta
            if (n <= 0) pending.remove(id) else pending[id] = n
        }
        Live.checking.value = pending.keys.toSet()
    }

    /** Starts a check from the UI. Survives leaving the screen. */
    fun checkNow(ctx: Context, serverId: String? = null): Job =
        AppScope.launch {
            try {
                check(ctx.applicationContext, serverId)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // A failed round from a tap must not take the app down; the next round tries again.
            }
        }

    /** Full rounds waiting for the lock. A second request while one waits adds nothing (taps, widget). */
    private val waitingFull = java.util.concurrent.atomic.AtomicInteger(0)

    /** Checks all servers, or only [serverId]. Rounds never overlap. */
    suspend fun check(ctx: Context, serverId: String? = null) = withContext(Dispatchers.IO) {
        val app = ctx.applicationContext
        val wanted = Store.servers().filter { serverId == null || it.id == serverId }.map { it.id }.toSet()
        if (wanted.isEmpty()) return@withContext
        if (serverId == null && waitingFull.getAndIncrement() > 0) {
            // That round has not started yet, so it will show the same thing this one would.
            waitingFull.decrementAndGet()
            return@withContext
        }
        mark(wanted, +1)
        var waiting = serverId == null
        try {
            mutex.withLock {
                if (waiting) {
                    waitingFull.decrementAndGet()
                    waiting = false
                }
                round(app, serverId)
            }
        } finally {
            // Cancelled while waiting for the lock: it no longer waits, or every later full round would be dropped.
            if (waiting) waitingFull.decrementAndGet()
            mark(wanted, -1)
        }
    }

    /**
     * Failures closer together than this count once toward "alert after N failures in a row",
     * so tapping refresh during a short blip does not reach the limit.
     */
    const val MIN_FAIL_GAP_MS = 20_000L

    private fun safeAdd(db: HistoryDb, r: CheckResult): Boolean = try {
        db.add(r)
        true
    } catch (_: Exception) {
        // Alerts matter more than the history; a full disk must not stop them.
        false
    }

    private suspend fun round(app: Context, serverId: String?) {
        // Read the list now, inside the lock, so edits made while waiting are used.
        val servers = Store.servers().filter { serverId == null || it.id == serverId }
        if (servers.isEmpty()) return

        val route = Net.route(app)
        Live.net.value = route.state

        if (route.state == NetState.Blocked || route.state == NetState.Offline) {
            // Never report results we cannot trust. No history, no down alerts.
            val why = if (route.state == NetState.Offline) en("Paused: no network") else en("Paused: VPN on")
            commit(app, pause(servers.flatMap { s -> s.targets().map { s to it } }, why), servers, fullRound = serverId == null)
            if (route.state == NetState.Blocked && !Store.pausedNotified(app)) {
                Notifier.paused(app)
                Store.setPausedNotified(app, true)
            }
            return
        }
        if (Store.pausedNotified(app)) {
            Notifier.cancelPaused(app)
            Store.setPausedNotified(app, false)
        }

        val settings = Store.settings()
        val timeout = settings.timeoutMs
        var results = coroutineScope {
            servers.flatMap { s -> s.targets().map { p -> async { probe(s, p, timeout, route) } } }.awaitAll()
        }

        // Something failed: is it the server, or the phone's internet? Ask a few well-known hosts.
        var noInternet = false
        if (settings.internetCheck && results.any { !it.ok && !it.skipped } && !internetWorks(settings, timeout, route)) {
            noInternet = true
            val failed = results.filter { !it.ok && !it.skipped }
            val paused = pause(failed.map { r -> servers.first { it.id == r.serverId } to r.target }, en("Paused: no internet"))
                .associateBy { it.key }
            results = results.map { paused[it.key] ?: it }
        }
        Live.net.value = if (noInternet) NetState.NoInternet else route.state

        val db = HistoryDb.get(app)
        // The list may have changed while checking: drop results of deleted or edited servers.
        val current = Store.servers().associateBy { it.id }
        val used = servers.associateBy { it.id }
        val valid = results.filter { r ->
            val now = current[r.serverId]
            val then = used[r.serverId]
            now != null && then != null && now.host == then.host && now.targets().any { it.code == r.target.code }
        }.map { r -> r.copy(serverName = current.getValue(r.serverId).name) }

        val now = System.currentTimeMillis()
        val downNow = HashMap<String, MutableList<CheckResult>>()
        val upNow = HashMap<String, MutableList<CheckResult>>()
        val warnings = ArrayList<CheckResult>()
        var historyChanged = false
        for (r in valid) {
            if (r.skipped) continue
            val prev = Store.lastState(app, r.key)
            if (r.ok) {
                if (Store.failures(app, r.key) != 0) Store.setFailures(app, r.key, 0, 0L)
                if (prev != true) {
                    historyChanged = safeAdd(db, r) || historyChanged
                    Store.setLastState(app, r.key, true)
                    if (prev == false) upNow.getOrPut(r.serverId) { ArrayList() } += r
                }
            } else {
                // Counts as down only after enough failed rounds in a row; the outage starts at the first one.
                val before = Store.failures(app, r.key)
                // Never longer than half the interval, so short intervals still count every round.
                val gap = minOf(MIN_FAIL_GAP_MS, settings.intervalSec * 500L)
                val counted = before > 0 && r.time - Store.lastFailure(app, r.key) < gap
                val fails = if (counted) before else before + 1
                val since = if (fails == 1 && !counted) r.time else Store.failingSince(app, r.key).takeIf { it > 0 } ?: r.time
                if (!counted) Store.setFailures(app, r.key, fails, since, r.time)
                if (prev != false && fails >= settings.failuresToAlert) {
                    historyChanged = safeAdd(db, r.copy(time = since)) || historyChanged
                    Store.setLastState(app, r.key, false)
                    downNow.getOrPut(r.serverId) { ArrayList() } += r
                }
            }
            val prevWarn = Store.lastWarn(app, r.key)
            if (r.warn != prevWarn) {
                Store.setLastWarn(app, r.key, r.warn)
                if (r.warn) warnings += r
            }
        }
        try {
            db.addSamples(valid)
        } catch (_: Exception) {
            // Stats are a convenience; a full disk must not stop alerts.
        }

        commit(app, valid, servers, fullRound = serverId == null)
        if (historyChanged) Live.historyVersion.update { it + 1 }

        val quiet = Alerts.inQuietHours(settings, Alerts.minuteOfDay(now))
        for ((id, downs) in downNow) {
            val s = current[id] ?: continue
            // Muted: no alert now, so none for the recovery either ([Store.lastAlert] stays 0).
            if (s.isMuted(now)) continue
            val allDown = valid.filter { it.serverId == id && !it.ok && !it.skipped }.ifEmpty { downs }
            Notifier.down(app, s, allDown, silent = quiet)
            Remote.down(app, s, allDown, null, silent = quiet)
            Store.setLastAlert(app, id, now)
        }
        for ((id, ups) in upNow) {
            if (id in downNow) continue
            val s = current[id] ?: continue
            // Only checks that were reported down keep the server down; a first failure below the limit does not.
            val stillDown = Live.results.value.values.any {
                // A paused check ("no internet") keeps its last state: still down if it was down.
                it.serverId == id && !it.ok && Store.lastState(app, it.key) == false
            }
            if (stillDown) continue
            val alerted = Store.lastAlert(app, id) > 0
            Store.setLastAlert(app, id, 0)
            if (!alerted || s.isMuted(now) || !settings.notifyRecovery) {
                // No "is back" for a "down" that was never sent; and the old "down" must not stay.
                Notifier.cancelServer(app, id)
                continue
            }
            Notifier.up(app, s, ups, silent = quiet)
            Remote.up(app, s, ups, silent = quiet)
        }
        // Still down: tell once if the alert was held back (muted when it went down), then every [Settings.repeatMin] minutes.
        for (s in servers) {
            val cur = current[s.id] ?: continue
            if (s.id in downNow || cur.isMuted(now)) continue
            val down = valid.filter { r -> r.serverId == s.id && !r.ok && !r.skipped && Store.lastState(app, r.key) == false }
            if (down.isEmpty()) continue
            val last = Store.lastAlert(app, s.id)
            if (last > 0 && (settings.repeatMin == 0 || now - last < settings.repeatMin * 60_000L)) continue
            run {
                val since = down.minOf { Store.failingSince(app, it.key).takeIf { t -> t > 0 } ?: it.time }
                Notifier.down(app, cur, down, silent = quiet, downFor = now - since)
                Remote.down(app, cur, down, now - since, silent = quiet)
                Store.setLastAlert(app, s.id, now)
            }
        }
        for (r in warnings) {
            val s = current[r.serverId] ?: continue
            if (s.isMuted(now)) continue
            Notifier.warning(app, r, silent = quiet)
            Remote.warning(app, s, r, silent = quiet)
        }
    }

    /** Results for checks that are not run now: the last real result stays visible, marked as not checked. */
    private fun pause(targets: List<Pair<Server, Probe>>, why: String): List<CheckResult> = targets.map { (s, p) ->
        val prev = Live.results.value[CheckResult.key(s.id, p)]
        prev?.copy(skipped = true, detail = why) ?: CheckResult(s.id, s.name, p, false, null, why, skipped = true)
    }

    /** True if any internet test host answers. A bad host list never blocks alerts. */
    private suspend fun internetWorks(settings: Settings, timeout: Int, route: Net.Route): Boolean {
        val hosts = (Input.hostPorts(settings.internetHosts) as? Input.Parsed.Ok)?.value ?: return true
        return coroutineScope {
            hosts.map { (h, p) ->
                async {
                    val job = probes.async { Checker.reachable(h, p, timeout, route.network) }
                    withTimeoutOrNull(Checker.hardLimitMs(timeout)) { job.await() } ?: false
                }
            }.awaitAll().any { it }
        }
    }

    /** Merges new results into [Live.results], keeping only targets that still exist. */
    private fun commit(app: Context, results: List<CheckResult>, checked: List<Server>, fullRound: Boolean) {
        val current = Store.servers()
        val valid = current.flatMap { s -> s.targets().map { CheckResult.key(s.id, it) } }.toSet()
        val checkedIds = checked.map { it.id }.toSet()
        Live.results.update { old ->
            (old + results.filter { it.serverId in checkedIds }.associateBy { it.key }).filterKeys { it in valid }
        }
        Store.saveResults(app, Live.results.value)
        if (fullRound) Store.setLastRun(app, System.currentTimeMillis())
        if (Live.monitoring.value) Notifier.refreshMonitor(app)
        Widgets.update(app)
    }

    /**
     * One check with a hard time limit, so a stuck lookup cannot hold up the whole round.
     * A failure is tried once more after a short pause before it counts: one lost packet is not an outage.
     */
    private suspend fun probe(s: Server, p: Probe, timeout: Int, route: Net.Route): CheckResult {
        val first = bounded(s, p, timeout, route)
        if (first.ok || first.skipped) return first
        delay(1_000)
        return bounded(s, p, timeout, route)
    }

    private suspend fun bounded(s: Server, p: Probe, timeout: Int, route: Net.Route): CheckResult {
        val job = probes.async { Checker.check(s, p, timeout, route.network) }
        return withTimeoutOrNull(Checker.hardLimitMs(timeout)) { job.await() }
            ?: CheckResult(s.id, s.name, p, false, null, en("Timeout"))
    }

    /** Called after a server is edited: forget state only for targets that changed. */
    fun serverEdited(ctx: Context, old: Server, new: Server) {
        val app = ctx.applicationContext
        val drop: Set<String> = if (old.host != new.host) {
            old.targets().map { CheckResult.key(old.id, it) }.toSet()
        } else {
            val keep = new.targets().map { it.code }.toSet()
            old.targets().filter { it.code !in keep }.map { CheckResult.key(old.id, it) }.toSet()
        }
        if (drop.isNotEmpty()) {
            Store.forget(app, old.id, drop)
            Live.results.update { it - drop }
            Store.saveResults(app, Live.results.value)
            // The removed check may have been the one that was down: clear its alert.
            val stillDown = new.targets().any { Store.lastState(app, CheckResult.key(new.id, it)) == false }
            if (!stillDown) {
                Notifier.cancelServer(app, new.id)
                Store.setLastAlert(app, new.id, 0)
            }
        }
        if (old.name != new.name) {
            Live.results.update { m -> m.mapValues { (_, r) -> if (r.serverId == new.id) r.copy(serverName = new.name) else r } }
        }
    }

    /** Called after a server is deleted. Late results of a running round are dropped by [round]. */
    fun serverDeleted(ctx: Context, s: Server) {
        val app = ctx.applicationContext
        Store.forget(app, s.id)
        Live.results.update { m -> m.filterKeys { !it.startsWith("${s.id}|") } }
        Store.saveResults(app, Live.results.value)
        Notifier.cancelServer(app, s.id)
        AppScope.launch(Dispatchers.IO) {
            try {
                HistoryDb.get(app).deleteStats(s.id)
            } catch (_: Exception) {
            }
        }
        Widgets.update(app)
    }
}

/** When alerts make no sound. Pure, unit tested. */
object Alerts {
    fun minuteOfDay(t: Long): Int {
        val c = java.util.Calendar.getInstance().apply { timeInMillis = t }
        return c.get(java.util.Calendar.HOUR_OF_DAY) * 60 + c.get(java.util.Calendar.MINUTE)
    }

    /** Quiet hours may pass midnight (23:00 to 07:00). Equal start and end means never. */
    fun inQuietHours(s: Settings, minute: Int): Boolean = s.quiet && if (s.quietFrom <= s.quietTo) {
        minute >= s.quietFrom && minute < s.quietTo
    } else {
        minute >= s.quietFrom || minute < s.quietTo
    }
}
