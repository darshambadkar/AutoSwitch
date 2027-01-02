package com.darsh.autoswitch

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.LocalTime
import java.time.ZonedDateTime

/**
 * Sleep time: every night AutoSwitch unregisters everything (Wi-Fi wake-ups, the watcher, the
 * geofence) and keeps a single alarm for the morning. In between, nothing of it runs at all.
 *
 * If you're out at bedtime it waits: your away switches stay as they are, and it starts when you're
 * back on your Wi-Fi or at your place. If you don't come home that night, it's skipped.
 */
object Sleep {
    private val mutex = Mutex()

    /** The bedtime or wake-up switches are running right now. */
    val busy get() = mutex.isLocked

    fun inWindow(s: Settings, t: LocalTime = LocalTime.now()): Boolean {
        if (!s.enabled || !s.sleepEnabled) return false
        val m = t.hour * 60 + t.minute
        val start = s.sleepStartMin
        val end = s.sleepEndMin
        return when {
            start == end -> false
            start < end -> m in start until end
            else -> m >= start || m < end // crosses midnight, e.g. 23:00 to 07:00
        }
    }

    /** When sleep time next starts (if awake) or ends (if asleep). */
    fun nextChange(s: Settings, now: ZonedDateTime = ZonedDateTime.now()): ZonedDateTime {
        val target = if (inWindow(s, now.toLocalTime())) s.sleepEndMin else s.sleepStartMin
        var t = now.toLocalDate().atTime(target / 60, target % 60).atZone(now.zone)
        if (!t.isAfter(now)) t = t.plusDays(1)
        return t
    }

    /** Whether you're home, as far as AutoSwitch knows. Off your Wi-Fi with Wi-Fi on, you may be on your way out. */
    private fun home() = Store.state.value.presence == Presence.HOME && WatcherService.instance?.offYourWifi != true

    /**
     * Enters or leaves sleep time to match the clock, or waits with it until you're home.
     * [unsure] means the phone just restarted, so you may have gone out (or come home) while it was off.
     * Returns true if sleep time just ended.
     */
    suspend fun sync(ctx: Context, unsure: Boolean = false): Boolean = mutex.withLock {
        val s = Store.settings.value
        val inside = inWindow(s)
        var woke = false
        if (inside && !Store.sleepActive.value) {
            // Without networks to come home to, only the clock counts.
            if (s.ssids.isEmpty() || (home() && !unsure)) {
                begin(ctx, s, "Sleep time started", emptyMap())
            } else if (!Store.sleepWaiting.value) {
                Store.setSleep(waiting = true)
                Store.log(
                    "Sleep time is waiting",
                    if (unsure) "It starts once AutoSwitch sees that you're home." else "You're out, so it starts when you're home.",
                )
            }
        } else if (!inside && Store.sleepWaiting.value) {
            // You never came home, so there's nothing to undo either.
            Store.setSleep()
            if (s.enabled && s.sleepEnabled) Store.log("Sleep time skipped", "You weren't home.")
        } else if (!inside && Store.sleepActive.value) {
            Store.setSleep()
            // If AutoSwitch itself was turned off, just stop sleeping without switching anything.
            if (s.enabled) {
                // The watcher starts first, because it keeps Android from stopping the app halfway.
                if (s.needsWatcher) Engine.startWatcher(ctx)
                val r = Actions.run(ctx, s.effectiveWakeActions)
                Engine.remember(Missed.WAKE, r)
                Engine.report(ctx, s, "Sleep time ended", r, Notifications.ID_SLEEP)
                WatcherService.instance?.giveTime(Engine.graceAfterSleep(s))
                Store.setPresence(Presence.UNKNOWN, Engine.AFTER_SLEEP) // now the watcher works out where you are
                woke = true
            }
        }
        schedule(ctx, s)
        woke
    }

    /**
     * You're home, so sleep time can start if it was waiting for that. Does the switches in [first] too,
     * unless bedtime has its own choice for them. Returns false if it wasn't waiting or is over already.
     */
    suspend fun start(ctx: Context, title: String, first: Map<Toggle, Mode> = emptyMap()): Boolean = mutex.withLock {
        val s = Store.settings.value
        if (!Store.sleepWaiting.value || !inWindow(s)) return false
        begin(ctx, s, title, first)
        true
    }

    private suspend fun begin(ctx: Context, s: Settings, title: String, first: Map<Toggle, Mode>) {
        // From here on nothing else reacts any more, e.g. to bedtime switching Wi-Fi off.
        Store.setSleep(active = true)
        val r = Actions.run(ctx, first + s.sleepActions.filterValues { it != Mode.SKIP })
        if (first.isNotEmpty()) Engine.remember(Missed.HOME, r)
        Engine.remember(Missed.BEDTIME, r)
        Engine.report(ctx, s, title, r, Notifications.ID_SLEEP)
    }

    private fun alarmIntent(ctx: Context) = PendingIntent.getBroadcast(
        ctx, 4, Intent(ctx, SleepReceiver::class.java),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun schedule(ctx: Context, s: Settings) {
        val am = ctx.getSystemService(AlarmManager::class.java) ?: return
        val pi = alarmIntent(ctx)
        if (!s.enabled || !s.sleepEnabled || s.sleepStartMin == s.sleepEndMin) {
            am.cancel(pi)
            return
        }
        val at = nextChange(s).toInstant().toEpochMilli()
        runCatching {
            // Two alarms a day. Exact ones fire on time even in Doze; the inexact
            // fallback may run a few minutes late if Android withholds exact alarms.
            val exact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()
            if (exact) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
            else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        }.onFailure {
            runCatching { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi) }
        }
    }
}
