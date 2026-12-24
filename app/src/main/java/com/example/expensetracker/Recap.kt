package com.example.expensetracker

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/** A finished month in a few sentences, compared with the month before it. */
object Recap {
    private fun amounts(vararg lists: JSONArray?): Map<String, Double> {
        val m = LinkedHashMap<String, Double>()
        lists.filterNotNull().forEach { a ->
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                val name = o.optString("name")
                if (name != Prefs.REPAY_TAG) m[name] = (m[name] ?: 0.0) + o.optDouble("amount")
            }
        }
        return m
    }

    /** Sentences for a "summary" reply; empty when there's nothing to say. */
    fun lines(j: JSONObject): List<String> {
        val prev = j.optJSONObject("previous") ?: return emptyList()
        if (j.optInt("count") == 0) return emptyList()
        val before = Calendar.getInstance().apply { clear(); set(j.optInt("year"), j.optInt("month") - 1, 1) }
        val beforeName = SimpleDateFormat("MMMM", Locale.getDefault()).format(before.time)
        val spent = j.optDouble("expense", 0.0)
        val now = amounts(j.optJSONArray("expense_categories"), j.optJSONArray("fixed_categories"))
        val out = mutableListOf<String>()

        val hasBefore = prev.optInt("count") > 0
        val diff = spent - prev.optDouble("expense", 0.0)
        out += when {
            !hasBefore -> "Spent ${Ui.money(spent)}. There are no $beforeName entries to compare with."
            abs(diff) < 1 -> "Spent ${Ui.money(spent)}, the same as $beforeName."
            else -> "Spent ${Ui.money(spent)}, ${Ui.money(abs(diff))} ${if (diff > 0) "more" else "less"} than $beforeName."
        }
        val onCards = j.optDouble("card_spent", 0.0)
        if (onCards > 0) out += "${Ui.money(onCards)} of that was on cards."
        now.maxByOrNull { it.value }?.let { out += "Most went on ${Ui.short(it.key)}, ${Ui.money(it.value)}." }
        if (hasBefore) {
            val then = amounts(prev.optJSONArray("categories"))
            val change = (now.keys + then.keys).associateWith { (now[it] ?: 0.0) - (then[it] ?: 0.0) }
            change.maxByOrNull { it.value }?.takeIf { it.value >= 1 }
                ?.let { out += "${Ui.short(it.key)} went up the most, by ${Ui.money(it.value)}." }
            change.minByOrNull { it.value }?.takeIf { it.value <= -1 }
                ?.let { out += "${Ui.short(it.key)} came down the most, by ${Ui.money(-it.value)}." }
        }
        val saved = j.optDouble("savings", 0.0)
        val income = j.optDouble("income", 0.0)
        if (saved > 0) out += "Put away ${Ui.money(saved)}" +
            (if (income > 0) ", ${(saved / income * 100).toInt()}% of what came in." else ".")
        return out
    }

    /** Sends the recap notification on the 1st at 10 am. Safe to call any time. */
    fun schedule(ctx: Context, policy: ExistingWorkPolicy = ExistingWorkPolicy.KEEP) {
        val next = Calendar.getInstance().apply {
            set(Calendar.DAY_OF_MONTH, 1)
            add(Calendar.MONTH, 1)
            set(Calendar.HOUR_OF_DAY, 10); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0)
        }
        val req = OneTimeWorkRequestBuilder<RecapWorker>()
            .setInitialDelay(next.timeInMillis - System.currentTimeMillis(), TimeUnit.MILLISECONDS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        WorkManager.getInstance(ctx).enqueueUniqueWork("recap", policy, req)
    }
}

class RecapWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result {
        val c = applicationContext
        if (Prefs.isSignedIn(c)) {
            val m = Calendar.getInstance().apply { set(Calendar.DAY_OF_MONTH, 1); add(Calendar.MONTH, -1) }
            val j = try {
                Api.callBlocking(c, "summary", JSONObject()
                    .put("year", m.get(Calendar.YEAR)).put("month", m.get(Calendar.MONTH)).put("scope", "family"))
            } catch (_: Exception) {
                if (runAttemptCount < 5) return Result.retry()
                null
            }
            val lines = j?.let { Recap.lines(it) }.orEmpty()
            if (lines.isNotEmpty()) notify(c, SimpleDateFormat("MMMM", Locale.getDefault()).format(m.time), lines)
        }
        Recap.schedule(c, ExistingWorkPolicy.APPEND_OR_REPLACE) // next month
        return Result.success()
    }

    private fun notify(c: Context, month: String, lines: List<String>) {
        if (Build.VERSION.SDK_INT >= 33 &&
            c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val nm = c.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel("recap", "Monthly recap", NotificationManager.IMPORTANCE_DEFAULT))
        val open = PendingIntent.getActivity(c, 7, Intent(c, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        nm.notify(7, Notification.Builder(c, "recap")
            .setSmallIcon(R.drawable.ic_bolt)
            .setContentTitle("$month recap")
            .setContentText(lines.first())
            .setStyle(Notification.BigTextStyle().bigText(lines.joinToString("\n")))
            .setContentIntent(open)
            .setAutoCancel(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .build())
    }
}
