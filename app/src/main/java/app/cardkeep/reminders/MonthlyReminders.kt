package app.cardkeep.reminders

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import app.cardkeep.CardsApp
import app.cardkeep.MainActivity
import app.cardkeep.R
import app.cardkeep.data.MonthlyDone
import app.cardkeep.data.MonthlyItem
import app.cardkeep.data.monthKey
import app.cardkeep.domain.Dates
import app.cardkeep.domain.Money
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/**
 * Reminders for monthly items: [LEADS] days before the due date at 9 am, until the item is ticked off for
 * that month. Alarms are identified by a data URI per item and slot, and everything is derived from the
 * items and their done months, so [rescheduleAll] is always safe (boot, the daily sweep, any edit).
 */
object MonthlyReminders {
    const val CHANNEL = "monthly_reminders"
    private const val ACTION_REMIND = "app.cardkeep.action.MONTHLY_REMIND"
    const val ACTION_DONE = "app.cardkeep.action.MONTHLY_DONE"
    const val ACTION_SNOOZE = "app.cardkeep.action.MONTHLY_SNOOZE"
    private const val EXTRA_MONTH = "month"
    private const val EXTRA_LEAD = "lead_days"

    /** 3 days before, and on the day. */
    private val LEADS = listOf(3, 0)
    private const val SNOOZE_SLOT = 99
    private val REMIND_TIME: LocalTime = LocalTime.of(9, 0)
    private val EVENING: LocalTime = LocalTime.of(19, 0)
    private val QUIET_FROM: LocalTime = LocalTime.of(21, 0)
    private const val CATCH_UP_DELAY_MS = 60_000L
    private const val PREFS = "reminders_fired"

    fun createChannel(context: Context) {
        val ch = NotificationChannel(CHANNEL, "Monthly reminders", NotificationManager.IMPORTANCE_HIGH)
            .apply { description = "Reminders for monthly items like money home or account top-ups" }
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
    }

    fun itemIdFrom(intent: Intent): Long? = intent.data?.pathSegments?.getOrNull(0)?.toLongOrNull()

    private fun pending(context: Context, itemId: Long, slot: Int, month: Int?, lead: Int?, flags: Int): PendingIntent? {
        val intent = Intent(context, MonthlyReminderReceiver::class.java)
            .setAction(ACTION_REMIND)
            .setData(Uri.parse("cards://monthly/$itemId/$slot"))
        if (month != null) intent.putExtra(EXTRA_MONTH, month)
        if (lead != null) intent.putExtra(EXTRA_LEAD, lead)
        return PendingIntent.getBroadcast(context, 0, intent, flags or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun set(context: Context, atMillis: Long, pi: PendingIntent) {
        val am = context.getSystemService(android.app.AlarmManager::class.java)
        if (Reminders.canExact(context)) am.setExactAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP, atMillis, pi)
        else am.setAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP, atMillis, pi)
    }

    fun cancel(context: Context, itemId: Long, includeSnooze: Boolean = true) {
        val am = context.getSystemService(android.app.AlarmManager::class.java)
        val slots = LEADS.indices + if (includeSnooze) listOf(SNOOZE_SLOT) else emptyList()
        for (slot in slots) pending(context, itemId, slot, null, null, PendingIntent.FLAG_NO_CREATE)?.let { am.cancel(it); it.cancel() }
        NotificationManagerCompat.from(context).cancel(notificationId(itemId))
    }

    /**
     * The month whose reminders are next: this month while it's open and not yet past due, otherwise next
     * month (an overdue item shows in red in the app; it isn't nagged about here).
     */
    private fun target(item: MonthlyItem, done: Set<Int>, today: LocalDate): YearMonth {
        val now = YearMonth.from(today)
        return if (monthKey(now) !in done && !item.dueDate(now).isBefore(today)) now else now.plusMonths(1)
    }

    fun schedule(context: Context, item: MonthlyItem, done: Set<Int>) {
        cancel(context, item.id, includeSnooze = false)
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val now = System.currentTimeMillis()
        val month = target(item, done, today)
        if (monthKey(month) in done) return
        val due = item.dueDate(month)
        LEADS.forEachIndexed { slot, lead ->
            val day = due.minusDays(lead.toLong())
            val at = day.atTime(REMIND_TIME).atZone(zone).toInstant().toEpochMilli()
            when {
                at > now -> pending(context, item.id, slot, monthKey(month), lead, PendingIntent.FLAG_UPDATE_CURRENT)?.let { set(context, at, it) }
                // Phone off at 9:00, or the item was added later today: catch today's reminder up once.
                day == today && !fired(context, item.id, monthKey(month), lead) ->
                    pending(context, item.id, slot, monthKey(month), lead, PendingIntent.FLAG_UPDATE_CURRENT)
                        ?.let { set(context, now + CATCH_UP_DELAY_MS, it) }
            }
        }
    }

    suspend fun reschedule(context: Context, itemId: Long) {
        val dao = CardsApp.from(context).db.monthly()
        val item = dao.items().firstOrNull { it.id == itemId } ?: return cancel(context, itemId)
        schedule(context, item, dao.done().filter { it.itemId == itemId }.map { it.month }.toSet())
    }

    suspend fun rescheduleAll(context: Context) {
        val dao = CardsApp.from(context).db.monthly()
        val done = dao.done().groupBy({ it.itemId }, { it.month })
        dao.items().forEach { schedule(context, it, done[it.id].orEmpty().toSet()) }
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // Shares the card reminders' store; the due epoch day in the middle lets Reminders prune old entries.
    private fun firedKey(itemId: Long, month: Int, lead: Int): String {
        val ym = YearMonth.of(month / 100, month % 100)
        return "m$itemId:${ym.atEndOfMonth().toEpochDay()}:$lead"
    }

    private fun fired(context: Context, itemId: Long, month: Int, lead: Int) =
        prefs(context).getBoolean(firedKey(itemId, month, lead), false)

    fun markFired(context: Context, itemId: Long, month: Int, lead: Int) {
        prefs(context).edit().putBoolean(firedKey(itemId, month, lead), true).apply()
    }

    /** 7 pm today, or in an hour if it's already evening; past 9 pm it moves to 9 am tomorrow. */
    fun snooze(context: Context, itemId: Long, month: Int) {
        val now = LocalDateTime.now()
        val evening = now.toLocalDate().atTime(EVENING)
        var at = if (now.isBefore(evening.minusMinutes(30))) evening else now.plusHours(1)
        if (at.toLocalTime().isAfter(QUIET_FROM)) at = at.toLocalDate().plusDays(1).atTime(REMIND_TIME)
        val millis = at.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        pending(context, itemId, SNOOZE_SLOT, month, null, PendingIntent.FLAG_UPDATE_CURRENT)?.let { set(context, millis, it) }
    }

    private fun notificationId(itemId: Long) = (itemId % 100_000).toInt() + 400_000

    fun show(context: Context, item: MonthlyItem, month: Int) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val due = item.dueDate(YearMonth.of(month / 100, month % 100))
        val days = ChronoUnit.DAYS.between(LocalDate.now(), due)
        val open = PendingIntent.getActivity(
            context, 3,
            Intent(context, MainActivity::class.java)
                .setData(Uri.parse("cards://monthly"))
                .putExtra(Notifications.EXTRA_OPEN_TAB, "monthly")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val amount = if (item.amountPaise > 0) "${Money.inr(item.amountPaise, true)} " else ""
        val n = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_card)
            .setContentTitle("${item.name} ${if (days < 0) "is overdue" else "due ${Dates.relative(days)}"}")
            .setContentText("${amount}by ${Dates.weekday(due)}" + if (item.note.isNotBlank()) " · ${item.note}" else "")
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setContentIntent(open)
            .setAutoCancel(true)
            .addAction(0, "Mark done", action(context, ACTION_DONE, item.id, month))
            .addAction(0, "Snooze to evening", action(context, ACTION_SNOOZE, item.id, month))
            .build()
        NotificationManagerCompat.from(context).notify(notificationId(item.id), n)
    }

    private fun action(context: Context, action: String, itemId: Long, month: Int): PendingIntent =
        PendingIntent.getBroadcast(
            context, 0,
            Intent(context, MonthlyReminderReceiver::class.java)
                .setAction(action)
                .setData(Uri.parse("cards://monthly-action/$itemId"))
                .putExtra(EXTRA_MONTH, month),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    internal fun monthFrom(intent: Intent) = intent.getIntExtra(EXTRA_MONTH, -1)
    internal fun leadFrom(intent: Intent) = intent.getIntExtra(EXTRA_LEAD, -1)
}

/** Shows a monthly reminder if the item still exists and isn't done for that month; handles its buttons. */
class MonthlyReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val itemId = MonthlyReminders.itemIdFrom(intent) ?: return
        val month = MonthlyReminders.monthFrom(intent).takeIf { it > 0 } ?: return
        val pending = goAsync()
        val app = CardsApp.from(context)
        app.scope.launch {
            try {
                val dao = app.db.monthly()
                val item = dao.items().firstOrNull { it.id == itemId } ?: return@launch
                val isDone = dao.observeDone().first().any { it.itemId == itemId && it.month == month }
                when (intent.action) {
                    MonthlyReminders.ACTION_DONE -> {
                        NotificationManagerCompat.from(context).cancel((itemId % 100_000).toInt() + 400_000)
                        if (!isDone) dao.markDone(MonthlyDone(itemId, month, LocalDate.now().toEpochDay(), item.amountPaise))
                        MonthlyReminders.reschedule(context, itemId)
                    }
                    MonthlyReminders.ACTION_SNOOZE -> {
                        NotificationManagerCompat.from(context).cancel((itemId % 100_000).toInt() + 400_000)
                        MonthlyReminders.snooze(context, itemId, month)
                    }
                    else -> {
                        val lead = MonthlyReminders.leadFrom(intent)
                        if (lead >= 0) MonthlyReminders.markFired(context, itemId, month, lead)
                        if (!isDone) MonthlyReminders.show(context, item, month)
                    }
                }
            } finally {
                pending.finish()
            }
        }
    }
}
