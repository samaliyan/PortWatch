package com.samaliyan.portwatch

import android.content.Context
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
        AppScope.launch { check(ctx.applicationContext, serverId) }

    /** Checks all servers, or only [serverId]. Rounds never overlap. */
    suspend fun check(ctx: Context, serverId: String? = null) = withContext(Dispatchers.IO) {
        val app = ctx.applicationContext
        val wanted = Store.servers().filter { serverId == null || it.id == serverId }.map { it.id }.toSet()
        if (wanted.isEmpty()) return@withContext
        mark(wanted, +1)
        try {
            mutex.withLock { round(app, serverId) }
        } finally {
            mark(wanted, -1)
        }
    }

    private suspend fun round(app: Context, serverId: String?) {
        // Read the list now, inside the lock, so edits made while waiting are used.
        val servers = Store.servers().filter { serverId == null || it.id == serverId }
        if (servers.isEmpty()) return

        val route = Net.route(app)
        Live.net.value = route.state

        if (route.state == NetState.Blocked || route.state == NetState.Offline) {
            // Never report results we cannot trust. No history, no down alerts.
            val why = if (route.state == NetState.Offline) "Paused: no network" else "Paused: VPN on"
            val skipped = servers.flatMap { s ->
                s.targets().map { p ->
                    // Keep the last real result visible; only mark it as not checked now.
                    val prev = Live.results.value[CheckResult.key(s.id, p)]
                    prev?.copy(skipped = true, detail = why) ?: CheckResult(s.id, s.name, p, false, null, why, skipped = true)
                }
            }
            commit(app, skipped, servers, fullRound = serverId == null)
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

        val timeout = Store.settings().timeoutMs
        val results = coroutineScope {
            servers.flatMap { s -> s.targets().map { p -> async { probe(s, p, timeout, route) } } }.awaitAll()
        }

        val db = HistoryDb.get(app)
        val recovery = Store.settings().notifyRecovery
        // The list may have changed while checking: drop results of deleted or edited servers.
        val current = Store.servers().associateBy { it.id }
        val used = servers.associateBy { it.id }
        val valid = results.filter { r ->
            val now = current[r.serverId]
            val then = used[r.serverId]
            now != null && then != null && now.host == then.host && now.targets().any { it.code == r.target.code }
        }.map { r -> r.copy(serverName = current.getValue(r.serverId).name) }

        val downNow = HashMap<String, MutableList<CheckResult>>()
        val upNow = HashMap<String, MutableList<CheckResult>>()
        var historyChanged = false
        for (r in valid) {
            if (r.skipped) continue
            val prev = Store.lastState(app, r.key)
            if (prev != r.ok) {
                db.add(r)
                historyChanged = true
                Store.setLastState(app, r.key, r.ok)
                if (!r.ok) downNow.getOrPut(r.serverId) { ArrayList() } += r
                else if (prev == false) upNow.getOrPut(r.serverId) { ArrayList() } += r
            }
            val prevWarn = Store.lastWarn(app, r.key)
            if (r.warn != prevWarn) {
                Store.setLastWarn(app, r.key, r.warn)
                if (r.warn) Notifier.warning(app, r)
            }
        }

        commit(app, valid, servers, fullRound = serverId == null)
        if (historyChanged) Live.historyVersion.update { it + 1 }

        for ((id, downs) in downNow) {
            val s = current[id] ?: continue
            val allDown = valid.filter { it.serverId == id && !it.ok && !it.skipped }
            Notifier.down(app, s, allDown.ifEmpty { downs })
        }
        if (recovery) {
            for ((id, ups) in upNow) {
                if (id in downNow) continue
                val s = current[id] ?: continue
                val stillDown = Live.results.value.values.any { it.serverId == id && !it.ok && !it.skipped }
                if (!stillDown) Notifier.up(app, s, ups)
            }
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
            ?: CheckResult(s.id, s.name, p, false, null, "Timeout")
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
    }
}
