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
 */
object Sleep {
    private val mutex = Mutex()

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

    /** Enters or leaves sleep time to match the clock. Returns true if sleep time just ended. */
    suspend fun sync(ctx: Context): Boolean = mutex.withLock {
        val s = Store.settings.value
        val inside = inWindow(s)
        var woke = false
        if (inside && !Store.sleepActive.value) {
            Store.setSleepActive(true)
            val r = Actions.run(ctx, s.sleepActions)
            Engine.remember(Missed.BEDTIME, r)
            Engine.report(ctx, s, "Sleep time started", r, Notifications.ID_SLEEP)
        } else if (!inside && Store.sleepActive.value) {
            Store.setSleepActive(false)
            // If AutoSwitch itself was turned off, just stop sleeping without switching anything.
            if (s.enabled) {
                val r = Actions.run(ctx, s.effectiveWakeActions)
                Engine.remember(Missed.WAKE, r)
                Engine.report(ctx, s, "Sleep time ended", r, Notifications.ID_SLEEP)
                woke = true
            }
        }
        schedule(ctx, s)
        woke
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
