package com.example.expensetracker

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Sends one entry to the sheet, or takes one back. WorkManager keeps the job while offline
 * and retries until the sheet confirms it, so a weak signal or a busy sheet never loses an entry.
 * Each entry carries a client-made id, so a retry never creates a duplicate row.
 */
class UploadWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {

    override fun doWork(): Result {
        if (!Prefs.isSignedIn(applicationContext)) return Result.retry() // wait for sign-in
        val id = inputData.getString("id") ?: return Result.failure()
        if (inputData.getString("op") == "delete") return takeBack(id)
        val body = JSONObject().apply {
            put("id", id)
            put("amount", inputData.getDouble("amount", 0.0))
            put("type", inputData.getString("type") ?: "Expense")
            put("category", inputData.getString("category") ?: "Miscellaneous")
            put("payment", inputData.getString("payment") ?: "GPay")
            put("ts", inputData.getLong("ts", System.currentTimeMillis()))
            put("note", inputData.getString("note") ?: "")
        }
        return try {
            Prefs.saveDebts(applicationContext, Api.callBlocking(applicationContext, "add", body))
            Outbox.remove(applicationContext, id)
            Result.success()
        } catch (_: Exception) {
            Result.retry()
        }
    }

    private fun takeBack(id: String): Result = try {
        Api.callBlocking(applicationContext, "delete", JSONObject().put("id", id))
        Outbox.confirmGone(applicationContext, id)
        Result.success()
    } catch (e: ApiException) {
        // Already gone from the sheet is what we wanted
        if (!e.auth && e.message.orEmpty().startsWith("Entry not found")) {
            Outbox.confirmGone(applicationContext, id)
            Result.success()
        } else Result.retry()
    } catch (_: Exception) {
        Result.retry()
    }

    companion object {
        /** Queues an entry and returns its id. */
        fun enqueue(ctx: Context, amount: Double, type: String, category: String, payment: String, note: String = ""): String {
            val id = UUID.randomUUID().toString()
            val ts = System.currentTimeMillis()
            Outbox.put(ctx, JSONObject()
                .put("id", id).put("amount", amount).put("type", type).put("category", category)
                .put("payment", payment).put("note", note).put("ts", ts))
            submit(ctx, id, workDataOf(
                "id" to id, "amount" to amount, "type" to type, "category" to category,
                "payment" to payment, "note" to note, "ts" to ts
            ))
            return id
        }

        /** Takes an entry back. Runs after its upload (same queue), so the two can't cross. */
        fun undo(ctx: Context, id: String) {
            Outbox.takeBack(ctx, id)
            submit(ctx, id, workDataOf("id" to id, "op" to "delete"))
        }

        /** Tries waiting entries again now, instead of when their next retry is due. */
        fun retryNow(ctx: Context) {
            val now = System.currentTimeMillis()
            Outbox.all(ctx).filter { now - it.optLong("ts") > 30_000 }.forEach { e ->
                val id = e.optString("id")
                submit(ctx, id, workDataOf(
                    "id" to id, "amount" to e.optDouble("amount"), "type" to e.optString("type"),
                    "category" to e.optString("category"), "payment" to e.optString("payment"),
                    "note" to e.optString("note"), "ts" to e.optLong("ts")
                ), ExistingWorkPolicy.REPLACE)
            }
        }

        private fun submit(ctx: Context, id: String, data: Data, policy: ExistingWorkPolicy = ExistingWorkPolicy.APPEND_OR_REPLACE) {
            val req = OneTimeWorkRequestBuilder<UploadWorker>()
                .setInputData(data)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(ctx).enqueueUniqueWork("entry-$id", policy, req)
        }
    }
}
