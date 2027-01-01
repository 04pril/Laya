package com.music.laya.data.sources

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.text.format.DateUtils
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.music.laya.MainActivity
import com.music.laya.R
import com.music.laya.auth.EncryptedPrefs
import com.music.laya.data.sources.lossless.LosslessProvider
import com.music.laya.data.sources.lossless.LosslessReminders
import com.music.laya.data.sources.lossless.VerificationLoss
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Android's half of [LosslessReminders]: schedules early silent renewal alarms well ahead of expiry
 * so Doze/inexact-alarm delays do not miss the session end, plus the final reminder leads that
 * surface a notification only if renewal still failed and the session remains near expiry.
 */
object LosslessReminderAlarms {
    private const val CHANNEL_ID = "lossless_sessions"
    internal const val EXTRA_PROVIDER = "lossless_provider"
    internal const val EXTRA_MINUTES = "lossless_minutes"
    internal const val EXTRA_NOTIFY_ON_FAILURE = "lossless_notify_on_failure"

    private const val MIDPOINT_SLOT = 120
    private val EARLY_LEADS_MINUTES = listOf(360, 180)
    internal val ALL_SLOTS = listOf(360, 180, MIDPOINT_SLOT) + LosslessReminders.LEADS_MINUTES
    private const val MIN_MIDPOINT_REMAINING_MS = 90 * 60_000L
    private const val STALE_ALARM_MARGIN_MS = 30 * 60_000L
    private const val RESTORE_RENEW_WINDOW_MS = 6 * 60 * 60_000L

    internal data class ScheduledAlarm(
        val slot: Int,
        val minutesBefore: Int,
        val triggerAtMs: Long,
        val notifyOnFailure: Boolean,
    )

    internal fun alarmPlan(nowMs: Long, expiresAtMs: Long): List<ScheduledAlarm> {
        val remaining = expiresAtMs - nowMs
        if (remaining <= 0L) return emptyList()
        val planned = mutableListOf<ScheduledAlarm>()
        for (lead in EARLY_LEADS_MINUTES) {
            val at = expiresAtMs - lead * 60_000L
            if (at > nowMs) {
                planned += ScheduledAlarm(slot = lead, minutesBefore = lead, triggerAtMs = at, notifyOnFailure = false)
            }
        }
        if (planned.isEmpty() && remaining > MIN_MIDPOINT_REMAINING_MS) {
            val at = nowMs + remaining / 2L
            val minutesBefore = ((expiresAtMs - at) / 60_000L).toInt().coerceAtLeast(1)
            planned += ScheduledAlarm(slot = MIDPOINT_SLOT, minutesBefore = minutesBefore, triggerAtMs = at, notifyOnFailure = false)
        }
        for (lead in LosslessReminders.LEADS_MINUTES) {
            val at = expiresAtMs - lead * 60_000L
            if (at > nowMs) {
                planned += ScheduledAlarm(slot = lead, minutesBefore = lead, triggerAtMs = at, notifyOnFailure = true)
            }
        }
        return planned
    }

    internal fun isAlreadySafelyRenewed(nowMs: Long, expiresAtMs: Long?, alarmMinutes: Int): Boolean {
        if (expiresAtMs == null) return false
        val safeMarginMs = alarmMinutes.coerceAtLeast(60) * 60_000L + STALE_ALARM_MARGIN_MS
        return expiresAtMs - nowMs > safeMarginMs
    }

    internal fun shouldNotifyFailure(
        notifyOnFailure: Boolean,
        nowMs: Long,
        expiresAtMs: Long?,
        alarmMinutes: Int,
        sessionLost: Boolean,
    ): Boolean = notifyOnFailure && (expiresAtMs != null || sessionLost) &&
        !isAlreadySafelyRenewed(nowMs, expiresAtMs, alarmMinutes)

    internal fun failureBody(nowMs: Long, expiresAtMs: Long?, loss: VerificationLoss?): Int = when {
        loss == VerificationLoss.Rejected -> R.string.lossless_verify_rejected_notice
        loss == VerificationLoss.Expired -> R.string.lossless_verify_expired_notice
        expiresAtMs != null && expiresAtMs > nowMs -> R.string.lossless_renew_failed_body
        else -> R.string.lossless_verify_expired_notice
    }

    internal fun shouldRenewOnRestore(nowMs: Long, expiresAtMs: Long?): Boolean =
        expiresAtMs != null && expiresAtMs > nowMs && expiresAtMs - nowMs <= RESTORE_RENEW_WINDOW_MS

    /** Call once at startup, after the sources are loaded. */
    fun install(context: Context, scope: CoroutineScope) {
        val app = context.applicationContext
        LosslessProvider.all.forEach { provider ->
            scope.launch {
                provider.session.expiresAtMs.collect { end ->
                    cancelAll(app, provider)
                    if (end == null) {
                        if (!provider.session.expired.value && provider.session.verificationLoss.value == null) {
                            dismiss(app, provider)
                        }
                        return@collect
                    }
                    scheduleAll(app, provider, System.currentTimeMillis(), end)
                }
            }
        }
    }

    internal fun rescheduleAll(context: Context, nowMs: Long = System.currentTimeMillis()) {
        val app = context.applicationContext
        LosslessProvider.all.forEach { provider ->
            cancelAll(app, provider)
            val end = provider.session.expiresAtMs.value ?: return@forEach
            scheduleAll(app, provider, nowMs, end)
        }
    }

    private fun cancelAll(app: Context, provider: LosslessProvider) {
        val manager = alarms(app)
        ALL_SLOTS.forEach { slot ->
            manager.cancel(alarm(app, provider, slot, slot, notifyOnFailure = slot in LosslessReminders.LEADS_MINUTES))
        }
        // Cancel legacy 1.9.8 alarms scheduled under provider.id.hashCode() * 100 + minutes.
        LosslessReminders.LEADS_MINUTES.forEach { lead ->
            manager.cancel(
                PendingIntent.getBroadcast(
                    app,
                    provider.id.hashCode() * 100 + lead,
                    Intent(app, LosslessReminderReceiver::class.java)
                        .putExtra(EXTRA_PROVIDER, provider.id)
                        .putExtra(EXTRA_MINUTES, lead),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                ),
            )
        }
    }

    private fun scheduleAll(app: Context, provider: LosslessProvider, nowMs: Long, endMs: Long) {
        val manager = alarms(app)
        alarmPlan(nowMs, endMs).forEach { item ->
            // Inexact: early slots sit hours ahead of expiry, so Doze batching lands well before the session ends.
            manager.setAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                item.triggerAtMs,
                alarm(app, provider, item.slot, item.minutesBefore, item.notifyOnFailure),
            )
        }
    }

    private fun alarms(context: Context) = context.getSystemService(AlarmManager::class.java)

    private fun alarm(
        context: Context,
        provider: LosslessProvider,
        slot: Int,
        minutes: Int,
        notifyOnFailure: Boolean,
    ): PendingIntent = PendingIntent.getBroadcast(
        context,
        requestCode(provider, slot),
        Intent(context, LosslessReminderReceiver::class.java)
            .putExtra(EXTRA_PROVIDER, provider.id)
            .putExtra(EXTRA_MINUTES, minutes)
            .putExtra(EXTRA_NOTIFY_ON_FAILURE, notifyOnFailure),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun requestCode(provider: LosslessProvider, slot: Int) = provider.id.hashCode() * 1000 + slot

    internal fun notifyFailed(
        context: Context, provider: LosslessProvider, minutes: Int,
        nowMs: Long, expiresAtMs: Long?, loss: VerificationLoss?,
        stillEligible: () -> Boolean = { true },
    ) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, context.getString(R.string.lossless_channel), NotificationManager.IMPORTANCE_DEFAULT),
        )
        val open = PendingIntent.getActivity(
            context,
            requestCode(provider, minutes),
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(EXTRA_PROVIDER, provider.id),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val body = failureBody(nowMs, expiresAtMs, loss)
        val approaching = body == R.string.lossless_renew_failed_body
        val title = if (approaching) R.string.lossless_expiring_title else R.string.lossless_verify_title
        val text = if (approaching) {
            val minutesLeft = 1 + (requireNotNull(expiresAtMs) - nowMs - 1) / 60_000L
            context.getString(body, minutesLeft)
        } else context.getString(body, provider.label)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_logo)
            .setContentTitle(context.getString(title, provider.label))
            .setContentText(text)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        if (!stillEligible()) {
            dismiss(context, provider)
            return
        }
        // Without the notification permission nothing shows; the in-app notice still covers the session's end.
        runCatching { NotificationManagerCompat.from(context).notify(provider.id.hashCode(), notification) }
    }

    internal fun dismiss(context: Context, provider: LosslessProvider) {
        NotificationManagerCompat.from(context).cancel(provider.id.hashCode())
    }
}

/** A reminder's alarm: renew quietly; only a genuine near-expiry failure reaches the shade. */
class LosslessReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val provider = intent.getStringExtra(LosslessReminderAlarms.EXTRA_PROVIDER)?.let(LosslessReminders::provider) ?: return
        val minutes = intent.getIntExtra(LosslessReminderAlarms.EXTRA_MINUTES, 0)
        val notifyOnFailure = intent.getBooleanExtra(LosslessReminderAlarms.EXTRA_NOTIFY_ON_FAILURE, true)
        val app = context.applicationContext
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                if (EncryptedPrefs.isTransientFallback("laya_lossless")) return@launch
                val beforeEnd = provider.session.expiresAtMs.value
                if (beforeEnd == null && !provider.session.expired.value && provider.session.verificationLoss.value == null) return@launch
                if (LosslessReminderAlarms.isAlreadySafelyRenewed(System.currentTimeMillis(), beforeEnd, minutes)) {
                    LosslessReminderAlarms.dismiss(app, provider)
                    return@launch
                }
                when (LosslessReminders.renew(provider)) {
                    is LosslessReminders.Outcome.Renewed -> LosslessReminderAlarms.dismiss(app, provider)
                    LosslessReminders.Outcome.Failed -> {
                        val afterEnd = provider.session.expiresAtMs.value
                        val loss = provider.session.verificationLoss.value
                        val sessionLost = provider.session.expired.value || loss != null
                        val now = System.currentTimeMillis()
                        if (LosslessReminderAlarms.shouldNotifyFailure(notifyOnFailure, now, afterEnd, minutes, sessionLost)) {
                            LosslessReminderAlarms.notifyFailed(app, provider, minutes, now, afterEnd, loss) {
                                provider.session.expiresAtMs.value != null ||
                                    provider.session.expired.value ||
                                    provider.session.verificationLoss.value != null
                            }
                        }
                    }
                }
                EncryptedPrefs.flush("laya_lossless")
            } finally {
                pending.finish()
            }
        }
    }
}

/** Re-arms lossless renewal alarms after device reboot or app update, renewing right away if close to expiry. */
class LosslessAlarmRestoreReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val app = context.applicationContext
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                if (EncryptedPrefs.isTransientFallback("laya_lossless")) return@launch
                val now = System.currentTimeMillis()
                // Stay within BroadcastReceiver's ~10s budget even if the network stalls right after boot.
                withTimeoutOrNull(8_000L) {
                    coroutineScope {
                        LosslessProvider.all
                            .filter { LosslessReminderAlarms.shouldRenewOnRestore(now, it.session.expiresAtMs.value) }
                            .map { provider -> async { runCatching { LosslessReminders.renew(provider) } } }
                            .awaitAll()
                    }
                }
                LosslessReminderAlarms.rescheduleAll(app)
                EncryptedPrefs.flush("laya_lossless")
            } finally {
                pending.finish()
            }
        }
    }
}

/** The failure notification, tapped: renew once more and say how it went. */
object LosslessRenewLink {
    fun consume(activity: MainActivity, intent: Intent?) {
        val provider = intent?.getStringExtra(LosslessReminderAlarms.EXTRA_PROVIDER)?.let(LosslessReminders::provider) ?: return
        intent.removeExtra(LosslessReminderAlarms.EXTRA_PROVIDER)
        val app = activity.applicationContext
        LosslessReminderAlarms.dismiss(app, provider)
        MainScope().launch {
            val message = when (val outcome = LosslessReminders.renew(provider)) {
                is LosslessReminders.Outcome.Renewed -> app.getString(
                    R.string.lossless_renewed_until, provider.label, formatEnd(app, outcome.untilMs),
                )
                LosslessReminders.Outcome.Failed -> app.getString(R.string.lossless_renew_failed, provider.label)
            }
            Toast.makeText(app, message, Toast.LENGTH_LONG).show()
        }
    }

    /** "18:42", with the date when it isn't today (a session runs hours, so it can end tomorrow). */
    private fun formatEnd(context: Context, ms: Long): String {
        val flags = DateUtils.FORMAT_SHOW_TIME or if (DateUtils.isToday(ms)) 0 else DateUtils.FORMAT_SHOW_DATE
        return DateUtils.formatDateTime(context, ms, flags)
    }
}
