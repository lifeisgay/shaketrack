package com.example.expensetracker

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar

/** Local settings, the signed-in session and cached category lists. */
object Prefs {
    private fun sp(c: Context) = c.getSharedPreferences("settings", Context.MODE_PRIVATE)

    // Defaults until the sheet's Lists tab has been fetched (see Code.gs for the same lists)
    private const val DEFAULT_EXPENSES = "Food,Fuel,Transport,Tea & snacks,Miscellaneous,Things bought"
    private const val DEFAULT_INCOMES = "Income,Passive income,Borrowed"
    private const val DEFAULT_SAVINGS = "Gold,Mutual funds / Investments,Bank / Cash savings"
    private const val DEFAULT_FIXED = "Rent – Bangalore,Rent V&B,Grocery,Electricity (EB) bill,Gas,Medicine,Maid salary,Mobile recharge,Loan repaid"
    private const val DEFAULT_CARDS = "ICICI card,Jupiter card,OneCard,Amazon Pay Later"
    private const val DEFAULT_PAYMENTS = "GPay,Cash,Card"

    /** The expense tag that asks what was bought. */
    const val THINGS_TAG = "Things bought"

    /** Money earned; asks what it is (salary, bonus...). */
    const val INCOME_TAG = "Income"

    /** Money in that's owed back; asks who it came from. */
    const val BORROW_TAG = "Borrowed"

    /** Pays back debt; not spending. */
    const val REPAY_TAG = "Loan repaid"

    /** Money moved to another family member, whose email is the note; not spending. */
    const val SENT_TAG = "Sent to family"

    private fun list(s: String) = s.split(",").map { it.trim() }.filter { it.isNotEmpty() }

    // --- Server config (baked into the build via res/values/config.xml) ---
    fun url(c: Context): String = c.getString(R.string.script_url).trim()
    fun webClientId(c: Context): String = c.getString(R.string.google_web_client_id).trim()
    fun isConfigured(c: Context): Boolean =
        url(c).startsWith("https://") && !webClientId(c).startsWith("PASTE_")

    // --- Session ---
    fun token(c: Context): String = sp(c).getString("token", "") ?: ""
    fun isSignedIn(c: Context): Boolean = token(c).isNotEmpty()
    fun name(c: Context): String = sp(c).getString("name", "") ?: ""
    fun email(c: Context): String = sp(c).getString("email", "") ?: ""
    fun isAdmin(c: Context): Boolean = sp(c).getBoolean("admin", false)

    fun saveSession(c: Context, token: String?, me: JSONObject?) {
        val e = sp(c).edit()
        if (token != null) e.putString("token", token)
        if (me != null) {
            e.putString("name", me.optString("name"))
                .putString("email", me.optString("email"))
                .putBoolean("admin", me.optBoolean("admin"))
        }
        e.apply()
    }

    fun clearSession(c: Context) {
        sp(c).edit().remove("token").remove("name").remove("email").remove("admin").remove("family").apply()
        cache(c).edit().clear().apply()
    }

    // --- Last replies from the sheet, shown while loading and when offline ---
    private fun cache(c: Context) = c.getSharedPreferences("cache", Context.MODE_PRIVATE)
    fun cached(c: Context, key: String): JSONObject? = try {
        cache(c).getString(key, null)?.let { JSONObject(it) }
    } catch (_: Exception) { null }
    fun putCache(c: Context, key: String, j: JSONObject) =
        cache(c).edit().putString(key, j.put("savedAt", System.currentTimeMillis()).toString()).apply()

    // --- Category lists cached from the sheet ---
    fun expenseCategories(c: Context): List<String> = list(sp(c).getString("expense_categories", DEFAULT_EXPENSES) ?: DEFAULT_EXPENSES)
    fun incomeCategories(c: Context): List<String> = list(sp(c).getString("income_categories", DEFAULT_INCOMES) ?: DEFAULT_INCOMES)
    fun savingsCategories(c: Context): List<String> = list(sp(c).getString("savings_categories", DEFAULT_SAVINGS) ?: DEFAULT_SAVINGS)
    fun fixedCategories(c: Context): List<String> = list(sp(c).getString("fixed_categories", DEFAULT_FIXED) ?: DEFAULT_FIXED)
    /** Credit cards: payment options under "Card", and also the card-bill tags. */
    fun cards(c: Context): List<String> = list(sp(c).getString("cards", DEFAULT_CARDS) ?: DEFAULT_CARDS)
    fun payments(c: Context): List<String> = list(sp(c).getString("payments", DEFAULT_PAYMENTS) ?: DEFAULT_PAYMENTS)

    /** Saves lists from a "login" or "lists" response. */
    fun saveLists(c: Context, j: JSONObject) {
        fun join(key: String): String? {
            val a: JSONArray = j.optJSONArray(key) ?: return null
            val l = (0 until a.length()).map { a.getString(it).trim() }.filter { it.isNotEmpty() }
            return if (l.isEmpty()) null else l.joinToString(",")
        }
        val e = sp(c).edit()
        join("expense_categories")?.let { e.putString("expense_categories", it) }
        join("income_categories")?.let { e.putString("income_categories", it) }
        join("payments")?.let { e.putString("payments", it) }
        join("savings_categories")?.let { e.putString("savings_categories", it) }
        join("fixed_categories")?.let { e.putString("fixed_categories", it) }
        join("cards")?.let { e.putString("cards", it) }
        j.optJSONArray("family")?.let { e.putString("family", it.toString()) }
        e.apply()
        saveDebts(c, j)
    }

    // --- Who money can be sent to ---
    /** Everyone in the family as (email, name). */
    fun family(c: Context): List<Pair<String, String>> {
        val a = try { JSONArray(sp(c).getString("family", "[]")) } catch (_: Exception) { JSONArray() }
        return (0 until a.length()).map { a.getJSONObject(it) }.map { it.optString("key") to it.optString("short") }
    }

    fun familyName(c: Context, email: String): String =
        family(c).firstOrNull { it.first == email }?.second ?: email.substringBefore('@')

    // --- Who the family owes ---
    fun saveDebts(c: Context, j: JSONObject) {
        j.optJSONArray("debts")?.let { sp(c).edit().putString("debts", it.toString()).commit() }
    }

    /** What's left to repay, per person ("" = no name was given). */
    fun owed(c: Context): List<Pair<String, Double>> = lenders(c).filter { it.second > 0.005 }

    /** Everyone money was ever borrowed from and what's left, 0 once repaid, counting entries still waiting on this phone. */
    fun lenders(c: Context): List<Pair<String, Double>> {
        val left = LinkedHashMap<String, Pair<String, Double>>()
        fun add(name: String, amount: Double) {
            val key = name.trim().lowercase()
            val now = left[key]
            left[key] = (now?.first ?: name.trim()) to ((now?.second ?: 0.0) + amount)
        }
        val a = try { JSONArray(sp(c).getString("debts", "[]")) } catch (_: Exception) { JSONArray() }
        for (i in 0 until a.length()) a.getJSONObject(i).let { add(it.optString("name"), it.optDouble("left")) }
        Outbox.all(c).forEach {
            when {
                it.optString("category").equals(BORROW_TAG, ignoreCase = true) -> add(it.optString("note"), it.optDouble("amount"))
                it.optString("category").equals(REPAY_TAG, ignoreCase = true) -> add(it.optString("note"), -it.optDouble("amount"))
            }
        }
        return left.values.map { it.first to maxOf(0.0, it.second) }.sortedByDescending { it.second }
    }

    // --- Quick entry ---
    fun lastPayment(c: Context): String = sp(c).getString("lastPayment", "GPay") ?: "GPay"
    fun setLastPayment(c: Context, p: String) = sp(c).edit().putString("lastPayment", p).apply()
    fun lastCard(c: Context): String = sp(c).getString("lastCard", "") ?: ""
    fun setLastCard(c: Context, card: String) = sp(c).edit().putString("lastCard", card).apply()

    /** Part of the day: 0 night, 1 morning, 2 midday, 3 evening. */
    private fun slot(ts: Long): Int =
        when (Calendar.getInstance().apply { timeInMillis = ts }.get(Calendar.HOUR_OF_DAY)) {
            in 5..10 -> 1
            in 11..15 -> 2
            in 16..21 -> 3
            else -> 0
        }

    /**
     * Tags in the order they're likely to be wanted now: what this phone logs most at this
     * time of day, then what it logs most overall, then the sheet's order.
     */
    fun byUsage(c: Context, tags: List<String>, now: Long = System.currentTimeMillis()): List<String> {
        val s = sp(c)
        val at = slot(now)
        return tags.withIndex().sortedWith(
            compareByDescending<IndexedValue<String>> { s.getInt("use$at:" + it.value, 0) }
                .thenByDescending { s.getInt("use:" + it.value, 0) }
                .thenBy { it.index }
        ).map { it.value }
    }

    /** Counts one use of a tag; [by] is -1 when an entry is undone. */
    fun countUse(c: Context, tag: String, by: Int = 1, ts: Long = System.currentTimeMillis()) {
        val s = sp(c)
        val e = s.edit()
        for (k in listOf("use:$tag", "use${slot(ts)}:$tag")) e.putInt(k, maxOf(0, s.getInt(k, 0) + by))
        e.apply()
    }

    /** Learns the time-of-day habits from entries logged before they were counted. Runs once. */
    fun learnHabits(c: Context, entries: JSONArray) {
        val s = sp(c)
        if (s.getBoolean("habitsLearned", false)) return
        val e = s.edit().putBoolean("habitsLearned", true)
        val counts = HashMap<String, Int>()
        for (i in 0 until entries.length()) {
            val o = entries.getJSONObject(i)
            if (o.optString("email") != email(c)) continue
            counts.merge("use${slot(o.optLong("ts"))}:${o.optString("category")}", 1, Int::plus)
        }
        counts.forEach { (k, n) -> e.putInt(k, maxOf(n, s.getInt(k, 0))) }
        e.apply()
    }

    // --- Shake trigger ---
    fun shakeEnabled(c: Context): Boolean = sp(c).getBoolean("shake", true)
    fun setShakeEnabled(c: Context, on: Boolean) = sp(c).edit().putBoolean("shake", on).apply()
}
