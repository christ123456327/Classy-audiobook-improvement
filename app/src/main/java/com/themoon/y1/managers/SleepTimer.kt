package com.themoon.y1.managers

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock

/**
 * Audiobook sleep timer: after the chosen minutes (at most [MAX_MINUTES]) it pauses the book, saves the place and
 * powers the device off (as the Power Off row of the Power screen does).
 *
 * It uses one system alarm that wakes the device at the end, and no wake lock while it waits, so a paused book
 * lets the player sleep as usual and the timer costs no battery. The wake lock is held for a short time at the end only.
 */
object SleepTimer {
    const val MAX_MINUTES = 120
    /** The choices of the menu, in minutes. */
    val CHOICES = intArrayOf(5, 10, 15, 30, 45, 60, 90, MAX_MINUTES)

    private var endAt = 0L
    private var active = false

    /** The minutes in [minutes], never more than [MAX_MINUTES] and at least 1. */
    fun clamp(minutes: Int): Int = minutes.coerceIn(1, MAX_MINUTES)

    @Synchronized
    fun isActive(): Boolean = active

    /** Whole minutes left (rounded up), 0 when no timer runs. */
    @Synchronized
    fun minutesLeft(): Int {
        if (!active) return 0
        val left = endAt - SystemClock.elapsedRealtime()
        return if (left <= 0) 1 else ((left + 59_999L) / 60_000L).toInt()
    }

    private fun alarmIntent(context: Context): PendingIntent {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        return PendingIntent.getBroadcast(context, 0, Intent(context, SleepTimerReceiver::class.java), flags)
    }

    @Synchronized
    fun start(context: Context, minutes: Int) {
        val app = context.applicationContext
        val alarms = app.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pending = alarmIntent(app)
        alarms.cancel(pending)
        val ms = clamp(minutes) * 60_000L
        endAt = SystemClock.elapsedRealtime() + ms
        active = true
        val at = endAt
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
            alarms.setExact(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pending)
        } else {
            alarms.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pending)
        }
    }

    @Synchronized
    fun cancel(context: Context) {
        val app = context.applicationContext
        (app.getSystemService(Context.ALARM_SERVICE) as AlarmManager).cancel(alarmIntent(app))
        active = false
        endAt = 0L
    }

    /** The alarm went off: pause the book, save the place, power off. */
    internal fun expire(context: Context) {
        synchronized(this) { active = false; endAt = 0L }
        val app = context.applicationContext
        // Keeps the CPU awake for the power off only
        val lock = (app.getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "classy:sleeptimer-end")
        try {
            lock.acquire(60_000L)
            PowerMenu.run(app, PowerMenu.Action.POWER_OFF) {
                try { if (lock.isHeld) lock.release() } catch (_: RuntimeException) {}
            }
        } catch (_: RuntimeException) {
        }
    }
}

/** Receives the sleep timer alarm. */
class SleepTimerReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        SleepTimer.expire(context)
    }
}
