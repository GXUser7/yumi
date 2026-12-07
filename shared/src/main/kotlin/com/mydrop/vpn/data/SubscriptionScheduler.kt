package com.mydrop.vpn.data

import com.mydrop.vpn.shared.R
import com.mydrop.vpn.core.model.Subscription
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Refreshes subscriptions on the cadence chosen in settings.
 *
 * A minute-by-minute check against each subscription's own `lastUpdatedEpochMillis` rather than a
 * timer counting down from app start. The timestamp is persisted, so the schedule survives the
 * process being killed and restarted — a phone that reopens the app four times an hour still gets
 * one refresh per interval, not four.
 *
 * This runs while the app's process does, which for a VPN client is most of the time the tunnel is
 * up. It is deliberately not an `AlarmManager` or a `WorkManager` job: waking a phone to re-read a
 * server list is a poor trade for the battery, and a list that refreshes when the app is next in
 * use is fresh exactly when it is about to be needed.
 */
class SubscriptionScheduler(
    private val profiles: ProfileRepository,
    private val settings: SettingsRepository,
    private val refresher: SubscriptionRefresher,
    private val logs: LogRepository,
    private val scope: CoroutineScope,
    /**
     * Whether opening the app is itself a reason to refresh.
     *
     * On for the television, where the app is opened to watch something and the server list has
     * usually been sitting untouched since the last time somebody did — an interval measured in
     * hours means the first thing the set does is connect through a list that may no longer
     * exist. Off on the phone, whose process is up most of the day anyway, so "startup" there
     * would mean whenever Android happened to kill it.
     */
    private val refreshOnStart: Boolean = false,
    /**
     * Whether periodic background ticks are allowed to fetch and parse subscriptions right now.
     *
     * On phones Android 17 kills cached processes (`importance=400`, `EXCESSIVE_CPU_USAGE`) that
     * exceed the ~2% cached CPU budget — refreshing a 750-server subscription every 30 minutes
     * while the tunnel is off and the UI is backgrounded hits that cap. Defaults to `true` so
     * existing callers and unit tests stay compatible.
     */
    private val shouldRunBackgroundTick: () -> Boolean = { true },
    /** Clock source for due-checks and in-process startup deduplication. Overridable in tests. */
    private val clock: () -> Long = System::currentTimeMillis,
) {

    /**
     * Last attempt per subscription and how many have failed in a row, so a failing one backs off
     * instead of being retried on the same fixed cooldown for the life of the process.
     */
    private data class Attempt(val atMillis: Long, val failures: Int)

    private val attempts = mutableMapOf<String, Attempt>()
    private val mutex = Mutex()

    fun start() {
        scope.launch {
            // Before the first tick rather than after it. The list is at its stalest exactly when
            // the app opens, and a minute of waiting is a minute spent offering servers that may
            // have been withdrawn — on a television, that minute is the whole of somebody's
            // patience for why the film has not started.
            if (refreshOnStart || settings.value.subscriptionUpdateOnStart) {
                runCatching { refreshDue(startup = true) }
                    .onFailure { logs.warn(R.string.log_auto_update_failed, it.message.orEmpty()) }
            }
            while (isActive) {
                delay(TICK_MILLIS)
                if (!shouldRunBackgroundTick()) continue
                runCatching { refreshDue() }
                    .onFailure { logs.warn(R.string.log_auto_update_failed, it.message.orEmpty()) }
            }
        }
    }

    /** Triggers a startup subscription refresh when the user opens the app, if enabled. */
    fun onAppOpened() {
        if (!refreshOnStart && !settings.value.subscriptionUpdateOnStart) return
        scope.launch {
            runCatching { refreshDue(startup = true) }
                .onFailure { logs.warn(R.string.log_auto_update_failed, it.message.orEmpty()) }
        }
    }

    /**
     * Prompts an immediate due-check when the app or tunnel becomes active again (e.g. VPN connects
     * or an Activity enters the foreground) so subscriptions that became overdue while cached
     * refresh promptly instead of waiting for the next periodic tick.
     */
    fun onBecameActive() {
        if (!settings.value.subscriptionAutoUpdate) return
        if (!shouldRunBackgroundTick()) return
        scope.launch {
            runCatching { refreshDue(startup = false) }
                .onFailure { logs.warn(R.string.log_auto_update_failed, it.message.orEmpty()) }
        }
    }

    private suspend fun refreshDue(startup: Boolean = false) = mutex.withLock {
        val current = settings.value
        if (startup) {
            if (!refreshOnStart && !current.subscriptionUpdateOnStart) return
        } else {
            if (!shouldRunBackgroundTick()) return
            if (!current.subscriptionAutoUpdate) return
        }
        val interval = current.subscriptionUpdateMinutes
        if (!startup && interval <= 0) return

        val subscriptions = profiles.state.value.subscriptions
        // Otherwise the map keeps a row for every subscription the user ever deleted.
        attempts.keys.retainAll(subscriptions.map { it.id }.toSet())

        subscriptions
            .filter { it.enabled && it.isDue(interval, startup) }
            .forEach { subscription ->
                val before = subscription.lastUpdatedEpochMillis
                logs.info(R.string.log_auto_update, refresher.refresh(subscription))

                // The refresher writes a fresh timestamp on success and only an error on failure,
                // so the timestamp is what says which happened.
                val succeeded = profiles.state.value.subscriptions
                    .firstOrNull { it.id == subscription.id }
                    ?.lastUpdatedEpochMillis != before
                val previousFailures = attempts[subscription.id]?.failures ?: 0
                attempts[subscription.id] = Attempt(
                    atMillis = clock(),
                    failures = if (succeeded) 0 else previousFailures + 1,
                )
            }
    }

    private fun Subscription.isDue(intervalMinutes: Int, startup: Boolean = false): Boolean {
        val now = clock()
        // Explicit app start refreshes immediately regardless of persisted `lastUpdatedEpochMillis`
        // so opening the app always updates to "just now" instead of staying stuck behind a
        // multi-minute floor. Only deduplicate rapid triggers inside the same process (such as
        // AppContainer.init calling start() milliseconds before Activity.onCreate calls
        // onAppOpened()).
        if (startup) {
            val lastAttemptAt = attempts[id]?.atMillis ?: return true
            return now - lastAttemptAt >= STARTUP_DEDUPE_MILLIS
        }
        // A subscription that has never answered has no timestamp to count from. Treating it as
        // due keeps a first fetch that failed from waiting out the whole interval, and the
        // backoff below is what stops that turning into a retry every ten minutes forever.
        val since = lastUpdatedEpochMillis ?: 0L
        val attempt = attempts[id]
        val cooldown = backoffFor(attempt?.failures ?: 0)
        val quietFor = now - (attempt?.atMillis ?: 0L)
        return now - since >= intervalMinutes * 60_000L && quietFor >= cooldown
    }

    /**
     * Ten minutes, then twenty, forty, and so on to an hour.
     *
     * A provider that is down stays down for longer than one cooldown, and the flat ten-minute
     * retry meant a dead subscription woke the radio six times an hour indefinitely — the removed
     * demo entry did exactly that against `example.com`, and a real subscription whose provider
     * has gone away behaves identically.
     */
    private fun backoffFor(failures: Int): Long =
        if (failures <= 0) {
            RETRY_COOLDOWN_MILLIS
        } else {
            (RETRY_COOLDOWN_MILLIS shl minOf(failures, MAX_BACKOFF_DOUBLINGS))
                .coerceAtMost(MAX_RETRY_COOLDOWN_MILLIS)
        }

    internal companion object {
        const val TICK_MILLIS = 60_000L
        const val STARTUP_DEDUPE_MILLIS = 15_000L
        const val RETRY_COOLDOWN_MILLIS = 10 * 60_000L
        const val MAX_RETRY_COOLDOWN_MILLIS = 60 * 60_000L
        const val MAX_BACKOFF_DOUBLINGS = 3
    }
}
