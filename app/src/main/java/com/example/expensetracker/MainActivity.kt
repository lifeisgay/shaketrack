package com.example.expensetracker

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import kotlinx.coroutines.CancellationException
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * The app: Google sign-in, then
 *  - Month: this month's money for the family, me or one person
 *  - Entries: the latest entries; tap to edit, hold to select several and delete them
 *  - Add: opens the quick-add sheet
 * Settings (shake, permissions, family members, account) is behind the name at the top.
 */
class MainActivity : Activity() {

    private val scope = MainScope()
    private fun dp(v: Int) = Ui.dp(this, v)

    private var tab = MONTH
    private val month: Calendar = Calendar.getInstance().apply { set(Calendar.DAY_OF_MONTH, 1) }
    /** Whose month: null = the family, "me", or a person's key from the sheet. */
    private var person: String? = null

    /** Whether the Debt list is open; it stays as it was when the month reloads. */
    private var debtOpen = false
    private var signInMessage: String? = null
    private var firstResume = true
    private var stripShown: String? = null
    private var watching: Job? = null
    /** Entries picked to delete or edit; null when not selecting. */
    private var picked: LinkedHashSet<String>? = null
    private lateinit var nav: LinearLayout
    private lateinit var pickBar: LinearLayout
    /** The sheet's version the open tab was loaded from; null until a reply arrives. */
    private var shownRev: String? = null

    private lateinit var body: LinearLayout
    private lateinit var scroller: ScrollView
    private lateinit var refresher: SwipeRefreshLayout
    private lateinit var title: TextView
    private lateinit var arrows: LinearLayout
    private lateinit var nameLink: TextView
    private val navItems = mutableListOf<LinearLayout>()

    /** Reloads the open tab as entries reach the sheet. */
    private val outboxListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        runOnUiThread { if (::body.isInitialized && navItems.isNotEmpty() && tab != SETTINGS) showTab(tab, keepScroll = true) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Ui.loadFonts(this)
        render()
        Updater.check(this, scope) // offers a newer build from GitHub Releases, if any
    }

    override fun onResume() {
        super.onResume()
        Updater.resume(this, scope) // continue an update after "Install unknown apps" was allowed
        if (Prefs.isSignedIn(this)) {
            ShakeService.start(this)
            Api.refreshLists(this)
            Recap.schedule(this)
            Outbox.prefs(this).registerOnSharedPreferenceChangeListener(outboxListener)
            // Coming back (after adding an entry or granting a permission): reload the tab
            if (!firstResume && ::body.isInitialized && navItems.isNotEmpty()) showTab(tab, keepScroll = true)
            UploadWorker.retryNow(this)
            watchSheet()
        }
        firstResume = false
    }

    /** While the app is open, asks the sheet every few seconds if anyone changed anything, and reloads if so. */
    private fun watchSheet() {
        watching?.cancel()
        watching = scope.launch {
            while (true) {
                delay(WATCH_MS)
                if (navItems.isEmpty() || tab == SETTINGS) continue
                try {
                    val rev = Api.call(this@MainActivity, "check").optString("rev")
                    if (shownRev == null || rev == shownRev || tab == SETTINGS) continue
                    shownRev = null // until the reload answers
                    Api.refreshLists(this@MainActivity)
                    showTab(tab, keepScroll = true)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: ApiException) {
                    if (e.auth) { signInMessage = e.message; render(); return@launch }
                } catch (_: Exception) {} // offline: the next round tries again
            }
        }
    }

    override fun onPause() {
        watching?.cancel()
        Outbox.prefs(this).unregisterOnSharedPreferenceChangeListener(outboxListener)
        super.onPause()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (picked != null) stopPicking()
        else if (navItems.isNotEmpty() && tab != MONTH) showTab(MONTH)
        else @Suppress("DEPRECATION") super.onBackPressed()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun render() {
        when {
            !Prefs.isConfigured(this) -> notConfiguredScreen()
            !Prefs.isSignedIn(this) -> signInScreen()
            else -> mainScreen()
        }
    }

    /** Runs a server call; shows errors, and drops back to sign-in if the session ended. */
    private fun launch(onFail: ((String) -> Unit)? = null, block: suspend () -> Unit) {
        scope.launch {
            val msg = try {
                block()
                return@launch
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException) {
                if (e.auth) {
                    signInMessage = e.message
                    render()
                    return@launch
                }
                e.message ?: "Something went wrong"
            } catch (_: IOException) {
                "Couldn't reach the sheet. Check your internet."
            } catch (e: Exception) {
                e.message ?: "Something went wrong"
            }
            if (onFail != null) onFail(msg) else toast(msg)
        }
    }

    /** Shown when a tab couldn't load and there's nothing saved to show instead. */
    private fun showError(holder: LinearLayout, msg: String) {
        if (!holder.isAttachedToWindow) return
        holder.removeAllViews()
        holder.addView(Ui.text(this, msg, 16f, Ui.SOFT).apply { setPadding(0, dp(32), 0, dp(16)) })
        holder.addView(Ui.button(this, "Try again", primary = false) { showTab(tab) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)))
    }

    // =========================================================================
    // Sign-in / not configured
    // =========================================================================

    private fun page() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(24), dp(32), dp(24), dp(32))
    }

    private fun notConfiguredScreen() {
        val root = page()
        root.addView(Ui.text(this, "ShakeTrack", 28f))
        root.addView(Ui.text(this,
            "This build isn't connected to a sheet yet.\n\nFill in script_url and google_web_client_id in app/src/main/res/values/config.xml, then rebuild.",
            16f, Ui.MUTED).apply { setPadding(0, dp(16), 0, 0) })
        setContentView(ScrollView(this).apply { setBackgroundColor(Ui.BG); addView(root) })
    }

    private fun signInScreen() {
        navItems.clear()
        val root = page()
        root.addView(Ui.space(this, 96))
        root.addView(Ui.text(this, "ShakeTrack", 34f))
        root.addView(Ui.text(this, "Shake your phone, type the amount, tap a tag. It lands in the family's Google Sheet.", 16f, Ui.MUTED).apply {
            setLineSpacing(0f, 1.2f)
            setPadding(0, dp(10), 0, dp(40))
        })

        val status = Ui.text(this, signInMessage ?: "", 15f, Ui.RED)
        lateinit var btn: Button
        btn = Ui.button(this, "Sign in with Google") {
            btn.isEnabled = false
            status.setTextColor(Ui.MUTED)
            status.text = "Signing in…"
            scope.launch {
                try {
                    val j = GoogleAuth.signIn(this@MainActivity)
                    if (j == null) {
                        status.text = ""
                    } else {
                        signInMessage = null
                        tab = MONTH
                        askNotificationPermission()
                        render()
                        ShakeService.start(this@MainActivity)
                        watchSheet()
                        return@launch
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: IOException) {
                    status.setTextColor(Ui.RED); status.text = "No connection to the sheet. Try again."
                } catch (e: Exception) {
                    status.setTextColor(Ui.RED); status.text = e.message ?: "Sign-in failed"
                }
                btn.isEnabled = true
            }
        }
        root.addView(btn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52)))
        root.addView(status.apply { setPadding(0, dp(18), 0, 0) })
        root.addView(Ui.text(this, "Only family members the admin has added can sign in.", 14f, Ui.MUTED).apply {
            setPadding(0, dp(20), 0, 0)
        })
        setContentView(ScrollView(this).apply { setBackgroundColor(Ui.BG); addView(root) })
    }

    // =========================================================================
    // Main shell: title line, content, bottom bar
    // =========================================================================

    private fun mainScreen() {
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Ui.BG) }

        // Title (the month, or the tab), month arrows, and the name that opens Settings
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(14), dp(12), 0)
        }
        title = Ui.text(this, "", 26f).apply { typeface = Ui.BOLD }.apply { maxLines = 1 }
        arrows = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(Ui.iconButton(this@MainActivity, R.drawable.ic_chevron_left, "Previous month", Ui.MUTED) { month.add(Calendar.MONTH, -1); showTab(MONTH) })
            addView(Ui.iconButton(this@MainActivity, R.drawable.ic_chevron_right, "Next month", Ui.MUTED) { month.add(Calendar.MONTH, 1); showTab(MONTH) })
        }
        nameLink = Ui.text(this, "", 16f, Ui.TEXT, bold = true).apply {
            gravity = Gravity.CENTER
            background = Ui.pressable(this@MainActivity, Ui.RAISED, 20)
            contentDescription = "Settings"
            setOnClickListener { showTab(SETTINGS) }
        }
        header.addView(title)
        header.addView(arrows)
        header.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        header.addView(nameLink, LinearLayout.LayoutParams(dp(40), dp(40)).apply { rightMargin = dp(6) })
        column.addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(64)))

        body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), 0, dp(16), dp(28))
        }
        scroller = ScrollView(this).apply { addView(body); isVerticalScrollBarEnabled = false }
        refresher = SwipeRefreshLayout(this).apply {
            setProgressBackgroundColorSchemeColor(Ui.RAISED)
            setColorSchemeColors(Ui.ACCENT)
            setOnRefreshListener {
                Api.refreshLists(this@MainActivity)
                UploadWorker.retryNow(this@MainActivity)
                showTab(tab, keepScroll = true)
            }
            addView(scroller)
        }
        column.addView(refresher, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        navItems.clear()
        nav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Ui.SURFACE)
            setPadding(dp(12), dp(8), dp(16), dp(10))
        }
        listOf(R.drawable.ic_month to "Month", R.drawable.ic_entries to "Entries").forEachIndexed { i, (icon, label) ->
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                isClickable = true
                background = Ui.pressable(this@MainActivity, 0, 14)
                setOnClickListener { showTab(i) }
                addView(Ui.icon(this@MainActivity, icon, Ui.MUTED, 22))
                addView(Ui.text(this@MainActivity, label, 13f, Ui.MUTED).apply { gravity = Gravity.CENTER; setPadding(0, dp(3), 0, 0) })
            }
            navItems.add(item)
            nav.addView(item, LinearLayout.LayoutParams(0, dp(52), 1f))
        }
        nav.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            isClickable = true
            background = Ui.pressable(this@MainActivity, Ui.ACCENT, 16, ripple = 0x33000000)
            setOnClickListener { startActivity(Intent(this@MainActivity, ExpenseActivity::class.java)) }
            addView(Ui.icon(this@MainActivity, R.drawable.ic_add, Ui.BG, 22))
            addView(Ui.text(this@MainActivity, "Add", 16f, Ui.BG, bold = true).apply { setPadding(dp(6), 0, dp(4), 0) })
        }, LinearLayout.LayoutParams(0, dp(52), 1.2f).apply { leftMargin = dp(8) })
        column.addView(nav)
        pickBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Ui.SURFACE)
            setPadding(dp(16), dp(8), dp(16), dp(10))
            visibility = View.GONE
        }
        column.addView(pickBar)

        setContentView(column)
        showTab(tab)
    }

    private fun showTab(i: Int, keepScroll: Boolean = false) {
        val y = if (keepScroll && i == tab) scroller.scrollY else 0
        tab = i
        if (i != ENTRIES) picked = null
        renderPickBar(emptyList())
        navItems.forEachIndexed { idx, item ->
            val color = if (idx == i) Ui.ACCENT else Ui.MUTED
            (item.getChildAt(0) as ImageView).imageTintList = android.content.res.ColorStateList.valueOf(color)
            (item.getChildAt(1) as TextView).setTextColor(if (idx == i) Ui.TEXT else Ui.MUTED)
            item.isSelected = idx == i
        }
        refresher.isEnabled = i != SETTINGS
        if (i == SETTINGS) refresher.isRefreshing = false
        arrows.visibility = if (i == MONTH) View.VISIBLE else View.GONE
        nameLink.text = Prefs.name(this).trim().take(1).uppercase().ifEmpty { "?" }
        nameLink.visibility = if (i == SETTINGS) View.INVISIBLE else View.VISIBLE
        title.text = when (i) {
            MONTH -> {
                val thisYear = month.get(Calendar.YEAR) == Calendar.getInstance().get(Calendar.YEAR)
                SimpleDateFormat(if (thisYear) "MMMM" else "MMM yyyy", Locale.getDefault()).format(month.time)
            }
            ENTRIES -> "Entries"
            else -> "Settings"
        }
        body.removeAllViews()
        when (i) {
            MONTH -> monthTab()
            ENTRIES -> entriesTab()
            else -> settingsTab()
        }
        // Saved figures are drawn straight away, so the old position is still there to return to
        scroller.post { scroller.scrollTo(0, y) }
    }

    private fun loading() = Ui.text(this, "Loading…", 15f, Ui.MUTED).apply { setPadding(0, dp(32), 0, 0) }

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    /**
     * Shows the last saved reply at once, then the fresh one. If the sheet can't be reached,
     * the saved one stays with a line saying how old it is.
     */
    private fun load(cacheKey: String, action: String, params: JSONObject, forTab: Int, holder: LinearLayout, fill: (JSONObject) -> Unit) {
        val saved = Prefs.cached(this, cacheKey)
        if (saved != null) fill(saved) else holder.addView(loading())
        launch({ msg ->
            refresher.isRefreshing = false
            shownRev = "" // reload once the sheet answers again
            when {
                tab != forTab || !holder.isAttachedToWindow -> {}
                saved == null -> showError(holder, msg)
                else -> {
                    val at = SimpleDateFormat("d MMM, h:mm a", Locale.getDefault()).format(Date(saved.optLong("savedAt")))
                    holder.addView(Ui.text(this, "Can't reach the sheet. Showing $at.", 14f, Ui.AMBER).apply { setPadding(0, dp(8), 0, dp(8)) }, 0)
                }
            }
        }) {
            val j = Api.call(this@MainActivity, action, params)
            Prefs.putCache(this@MainActivity, cacheKey, j)
            refresher.isRefreshing = false
            if (tab != forTab || !holder.isAttachedToWindow) return@launch
            shownRev = j.optString("rev").ifEmpty { null }
            holder.removeAllViews()
            fill(j)
        }
    }

    // =========================================================================
    // Month
    // =========================================================================

    private fun monthTab() {
        val who = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        body.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(who) })
        val holder = column()
        body.addView(holder)

        val y = month.get(Calendar.YEAR)
        val m = month.get(Calendar.MONTH)
        val params = JSONObject().put("year", y).put("month", m)
        when (val p = person) {
            null -> params.put("scope", "family")
            "me" -> params.put("scope", "me")
            else -> params.put("scope", "person").put("person", p)
        }
        renderPeople(who, null)
        load("month:$y-$m:${person ?: "family"}", "summary", params, MONTH, holder) { j ->
            renderPeople(who, j.optJSONArray("persons"))
            fillMonth(holder, j)
        }
    }

    /** Family, Me, then everyone else who has logged something. */
    private fun renderPeople(row: LinearLayout, persons: JSONArray?) {
        row.removeAllViews()
        val options = mutableListOf<Pair<String?, String>>(null to "Family", "me" to "Me")
        if (persons != null) for (k in 0 until persons.length()) {
            val p = persons.getJSONObject(k)
            if (!p.optBoolean("me")) options.add(p.optString("key") to p.optString("short").ifEmpty { p.optString("name").substringBefore(' ') })
        }
        options.forEach { (key, label) ->
            val on = person == key
            row.addView(FrameLayout(this).apply { // 48dp to touch, 36dp to look at
                isClickable = true
                setOnClickListener { person = key; showTab(MONTH) }
                addView(Ui.text(this@MainActivity, label, 14f, if (on) Ui.TEXT else Ui.MUTED, bold = on).apply {
                    gravity = Gravity.CENTER
                    isSelected = on
                    setPadding(dp(16), 0, dp(16), 0)
                    if (on) background = Ui.round(this@MainActivity, Ui.RAISED, 18)
                }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36), Gravity.CENTER))
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)))
        }
    }

    private fun fillMonth(holder: LinearLayout, j: JSONObject) {
        val now = Calendar.getInstance()
        val monthsAgo = (now.get(Calendar.YEAR) - month.get(Calendar.YEAR)) * 12 + now.get(Calendar.MONTH) - month.get(Calendar.MONTH)

        val spentBy = LinkedHashMap<String, Double>()
        for (key in listOf("expense_categories", "fixed_categories")) {
            val a = j.optJSONArray(key) ?: continue
            for (k in 0 until a.length()) {
                val o = a.getJSONObject(k)
                if (o.optString("name") != Prefs.REPAY_TAG) spentBy.merge(o.optString("name"), o.optDouble("amount"), Double::plus)
            }
        }
        val byTag = spentBy.entries.sortedByDescending { it.value }.map { it.key to it.value }

        // Card purchases stay out of the balance until the card's bill is paid
        val cards = (j.optJSONArray("cards") ?: JSONArray()).let { a -> (0 until a.length()).map { a.getJSONObject(it) } }
        val onCards = cards.sumOf { it.optDouble("spent", 0.0) }
        val cashTags = j.optJSONArray("cash_categories")?.let { a ->
            (0 until a.length()).map { a.getJSONObject(it) }.filter { it.optString("name") != Prefs.REPAY_TAG }
                .map { it.optString("name") to it.optDouble("amount") }
        } ?: byTag
        holder.addView(monthPanel(j.optDouble("income", 0.0), j.optDouble("expense", 0.0) - onCards, j.optDouble("savings", 0.0),
            j.optDouble("card_paid", 0.0), onCards, cashTags, j.optDouble("sent", 0.0), j.optDouble("received", 0.0),
            j.optDouble("borrowed_in", 0.0), j.optDouble("repaid_out", 0.0), j.optDouble("carried", 0.0), j.optBoolean("had_money"),
            j.optJSONArray("earnings")?.takeIf { it.length() > 0 }?.let { { earnedDialog(j) } }))
        cardPanel(holder, cards)

        val moves = j.optJSONArray("moves") ?: JSONArray()
        if (moves.length() > 0) rows(holder, "Between family", (0 until moves.length()).map { moves.getJSONObject(it) }.flatMap {
            val name = it.optString("name")
            listOf("Sent to $name" to it.optDouble("sent"), "Received from $name" to it.optDouble("received"))
                .filter { (_, v) -> v > 0 }
                .map { (label, v) -> Line(label, v, R.drawable.tag_person, Ui.byName(name)) }
        })

        val waiting = Outbox.all(this).size
        if (waiting > 0) holder.addView(Ui.text(this,
            "$waiting ${if (waiting == 1) "entry" else "entries"} waiting to upload, not counted here yet.", 14f, Ui.AMBER)
            .apply { setPadding(dp(4), dp(12), 0, 0) })

        // A finished month gets its recap; the first week of a month links back to the last one
        if (monthsAgo > 0) {
            val lines = Recap.lines(j)
            if (lines.isNotEmpty()) {
                holder.addView(Ui.heading(this, "Recap"))
                holder.addView(Ui.panel(this).apply {
                    lines.forEachIndexed { i, line ->
                        if (i > 0) addView(Ui.hairline(this@MainActivity))
                        addView(Ui.text(this@MainActivity, line, 15f, if (i == 0) Ui.TEXT else Ui.SOFT).apply {
                            setLineSpacing(0f, 1.15f)
                            setPadding(0, dp(11), 0, dp(11))
                        })
                    }
                })
            }
        } else if (monthsAgo == 0 && now.get(Calendar.DAY_OF_MONTH) <= 7) {
            val last = (month.clone() as Calendar).apply { add(Calendar.MONTH, -1) }
            val name = SimpleDateFormat("MMMM", Locale.getDefault()).format(last.time)
            holder.addView(Ui.space(this, 12))
            holder.addView(Ui.panel(this).apply { addView(tapRow("$name recap") { month.add(Calendar.MONTH, -1); showTab(MONTH) }) })
        }

        val days = j.optJSONArray("days")
        if (days != null && j.optDouble("everyday") > 0) {
            val today = if (monthsAgo == 0) now.get(Calendar.DAY_OF_MONTH) else 0
            holder.addView(dayPanel((0 until days.length()).map { days.optDouble(it) }, today, j.optDouble("everyday")))
        }

        if (spentBy.isNotEmpty()) {
            holder.addView(Ui.heading(this, if (onCards > 0) "Where it went, cards included" else "Where it went"))
            val panel = Ui.panel(this).also { holder.addView(it) }
            byTag.forEach { (name, amt) ->
                panel.addView(barRow(name, Ui.money(amt), amt / byTag.first().second, Ui.tagColor(name)))
            }
        }

        // Limits are for the family's spending together
        j.optJSONArray("budgets")?.let { if (person == null) limits(holder, it, spentBy) }

        val owe = j.optDouble("owe", 0.0)
        val borrowed = j.optDouble("borrowed", 0.0)
        val repaid = j.optDouble("repaid", 0.0)
        val debts = j.optJSONArray("debts")
        if (debts != null) debtPanel(holder, owe, (0 until debts.length()).map { debts.getJSONObject(it) })
        else if (owe > 0.005 || borrowed > 0 || repaid > 0) rows(holder, "Debt", listOfNotNull( // saved by an older build
            Line("Owed", owe, R.drawable.tag_other),
            if (borrowed > 0) Line("Borrowed this month", borrowed, R.drawable.tag_borrow) else null,
            if (repaid > 0) Line("Repaid this month", repaid, R.drawable.tag_repay) else null))

        val put = j.optJSONArray("savings_categories") ?: JSONArray()
        if (put.length() > 0) rows(holder, "Put away", (0 until put.length()).map { put.getJSONObject(it) }
            .map { Line(Ui.short(it.optString("name")), it.optDouble("amount"), Ui.tagIcon(it.optString("name")), Ui.tagColor(it.optString("name"))) })

        val people = j.optJSONArray("people")
        if (person == null && people != null && people.length() > 1) rows(holder, "Who spent it",
            (0 until people.length()).map { people.getJSONObject(it) }
                .map { Line(it.optString("name"), it.optDouble("expense"), R.drawable.tag_person, Ui.byName(it.optString("name"))) })

        if (j.optInt("count") == 0) holder.addView(Ui.text(this, "No entries this month.", 16f, Ui.MUTED).apply { setPadding(dp(4), dp(24), 0, 0) })
    }

    /** A closed Debt row; tapping it lists everyone money was borrowed from. Someone fully repaid is struck through. */
    private fun debtPanel(holder: LinearLayout, owe: Double, debts: List<JSONObject>) {
        if (debts.isEmpty()) return
        holder.addView(Ui.space(this, 12))
        val outer = Ui.panel(this).also { holder.addView(it) }
        val panel = column()
        val arrow = Ui.icon(this, R.drawable.ic_chevron_right, Ui.MUTED, 20)
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
            isClickable = true
            background = Ui.pressable(this@MainActivity, 0, Ui.RADIUS)
            addView(Ui.text(this@MainActivity, "Debt", 16f), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(arrow)
        }
        fun show() {
            panel.visibility = if (debtOpen) View.VISIBLE else View.GONE
            arrow.rotation = if (debtOpen) 90f else 0f
            head.contentDescription = if (debtOpen) "Debt, tap to close" else "Debt, tap to open"
        }
        head.setOnClickListener { debtOpen = !debtOpen; show() }
        show()
        outer.addView(head)
        outer.addView(panel)
        debts.forEach { d ->
            val left = d.optDouble("left")
            val borrowed = d.optDouble("borrowed")
            val repaid = d.optDouble("repaid")
            val done = left <= 0.005
            panel.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(62)
                addView(Ui.tile(this@MainActivity, R.drawable.tag_person, if (done) Ui.LINE_STRONG else Ui.byName(d.optString("name"))))
                addView(column().apply {
                    addView(Ui.text(this@MainActivity, d.optString("name").ifEmpty { "No name" }, 16f, if (done) Ui.MUTED else Ui.TEXT)
                        .apply { if (done) strike(this) })
                    addView(Ui.text(this@MainActivity, when {
                        done -> "Fully repaid"
                        repaid > 0 -> "${Ui.money(repaid)} repaid of ${Ui.money(borrowed)}"
                        else -> "Nothing repaid yet"
                    }, 14f, Ui.MUTED).apply { setPadding(0, dp(2), 0, 0) })
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(Ui.amount(this@MainActivity, Ui.money(if (done) borrowed else left), 16f, if (done) Ui.MUTED else Ui.TEXT)
                    .apply { typeface = Ui.MEDIUM; if (done) strike(this) })
            })
            panel.addView(insetLine())
        }
        panel.addView(totalRow("Left to repay", owe))
    }

    /** The last line of a list: what it adds up to. */
    private fun totalRow(label: String, value: Double) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(48)
        addView(Ui.text(this@MainActivity, label, 15f, Ui.MUTED), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        addView(Ui.amount(this@MainActivity, Ui.money(value), 16f).apply { typeface = Ui.MEDIUM })
    }

    private fun strike(t: TextView) { t.paintFlags = t.paintFlags or android.graphics.Paint.STRIKE_THRU_TEXT_FLAG }

    /** Each card: what was spent on it this month, and what's still to pay on it. Tapping one lists what was bought. */
    private fun cardPanel(holder: LinearLayout, cards: List<JSONObject>) {
        val used = cards.filter { it.optDouble("spent") > 0 || it.optDouble("due") > 0.005 }
        if (used.isEmpty()) return
        holder.addView(Ui.heading(this, "Spent on cards"))
        val panel = Ui.panel(this).also { holder.addView(it) }
        used.forEach { card ->
            val due = card.optDouble("due")
            panel.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(62)
                addView(Ui.tile(this@MainActivity, R.drawable.tag_card, Ui.NOTE_500))
                addView(column().apply {
                    addView(Ui.text(this@MainActivity, Ui.short(card.optString("name")), 16f))
                    addView(Ui.text(this@MainActivity, if (due > 0.005) "${Ui.money(due)} to pay" else "Nothing to pay", 14f,
                        if (due > 0.005) Ui.AMBER else Ui.MUTED).apply { setPadding(0, dp(2), 0, 0) })
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(Ui.amount(this@MainActivity, Ui.money(card.optDouble("spent")), 16f).apply { typeface = Ui.MEDIUM })
                val items = card.optJSONArray("items")
                if (items != null && items.length() > 0) {
                    addView(Ui.icon(this@MainActivity, R.drawable.ic_chevron_right, Ui.MUTED, 18))
                    isClickable = true
                    background = Ui.pressable(this@MainActivity, 0, Ui.RADIUS)
                    setOnClickListener { cardDialog(card, items) }
                } else addView(View(this@MainActivity), LinearLayout.LayoutParams(dp(18), 1)) // amounts stay in line
            })
            panel.addView(insetLine())
        }
        panel.addView(totalRow("Spent this month", used.sumOf { it.optDouble("spent") }))
        panel.addView(totalRow("Left to pay", used.sumOf { maxOf(0.0, it.optDouble("due")) }))
        panel.addView(Ui.text(this, "Comes off your balance when you pay the bill.", 14f, Ui.MUTED).apply { setPadding(0, dp(2), 0, dp(10)) })
    }

    /**
     * What's left, over one strip that is everything there was to spend: a piece for each tag it was
     * spent on, pieces for card bills and what was put away, and the empty end is what's left.
     * [spent] and [byTag] leave out card purchases ([onCards]); [bills] is card bills paid.
     * [sent] and [received] is money between family members, for one person's month.
     * [borrowed] and [repaid] leave out loans from before they counted in what's left.
     * [carried] is what was left when the month began, below zero if it was overspent; [hadMoney] is
     * whether any money had come in before it.
     * [onEarned] opens what was earned, when there's anything to list.
     */
    private fun monthPanel(income: Double, spent: Double, saved: Double, bills: Double, onCards: Double, byTag: List<Pair<String, Double>>,
                           sent: Double, received: Double, borrowed: Double, repaid: Double,
                           carried: Double, hadMoney: Boolean,
                           onEarned: (() -> Unit)?): View {
        val cameIn = income + received + borrowed
        val left = carried + cameIn - spent - saved - bills - sent - repaid
        val panel = Ui.panel(this, padDp = 20).apply {
            setPadding(paddingLeft, dp(18), paddingRight, dp(18))
            (layoutParams as LinearLayout.LayoutParams).topMargin = dp(6)
        }
        // Someone who only logs spending has nothing to be over: lead with what they spent
        val spender = person != null && !hadMoney && cameIn + sent + repaid == 0.0 && spent + onCards > 0
        // Below zero only because of what was sent on, repaid or already short isn't overspending
        val below = if (left + sent + repaid - minOf(carried, 0.0) >= 0) "Short" else "Overspent"
        panel.addView(Ui.text(this, if (spender) "Spent" else if (left >= 0) "Left" else below, 15f, Ui.MUTED))
        panel.addView(Ui.amount(this, Ui.money(if (spender) spent else left), 44f, if (spender || left >= 0) Ui.TEXT else Ui.RED).apply { typeface = Ui.BOLD; letterSpacing = -0.025f })

        val whole = maxOf(cameIn + maxOf(carried, 0.0), spent + saved + bills + sent + repaid)
        if (whole > 0) {
            class Piece(val v: Double, val color: Int, val icon: Int?)
            val pieces = byTag.take(5).mapTo(mutableListOf()) { (t, v) -> Piece(v, Ui.tagColor(t), Ui.tagIcon(t)) }
            byTag.drop(5).sumOf { it.second }.let { if (it > 0) pieces += Piece(it, Ui.NOTE_500, null) }
            if (bills > 0) pieces += Piece(bills, Ui.NOTE_500, R.drawable.tag_card)
            if (saved > 0) pieces += Piece(saved, Ui.GOLD, R.drawable.tag_gold)
            if (sent > 0) pieces += Piece(sent, Ui.byName("Sent"), R.drawable.tag_person)
            if (repaid > 0) pieces += Piece(repaid, Ui.NOTE_500, R.drawable.tag_repay)
            if (left > 0) pieces += Piece(left, Ui.RAISED, null)
            val strip = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                contentDescription = "Spent ${Ui.money(spent)}, card bills ${Ui.money(bills)}, saved ${Ui.money(saved)}, sent ${Ui.money(sent)}, repaid ${Ui.money(repaid)}, of ${Ui.money(cameIn + maxOf(carried, 0.0))}"
                pieces.forEachIndexed { i, p ->
                    addView(FrameLayout(this@MainActivity).apply {
                        background = Ui.round(this@MainActivity, p.color, 7)
                        if (p.icon != null && p.v / whole > 0.11) addView(Ui.icon(this@MainActivity, p.icon, Ui.BG, 20),
                            FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
                    }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, maxOf((p.v / whole).toFloat(), 0.015f))
                        .apply { if (i > 0) leftMargin = dp(3) })
                }
            }
            panel.addView(strip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply { topMargin = dp(14); bottomMargin = dp(18) })
            // Laid out once per month or person opened, not on every refresh
            val key = "${month.get(Calendar.YEAR)}-${month.get(Calendar.MONTH)}-$person"
            if (key != stripShown) {
                stripShown = key
                for (i in 0 until strip.childCount) strip.getChildAt(i).apply {
                    alpha = 0f; translationX = -dp(14).toFloat()
                    animate().alpha(1f).translationX(0f).setStartDelay(60L * i).setDuration(260).start()
                }
            }
        }

        val figures = listOf("Earned" to income, "Spent" to spent, "Saved" to saved) +
            (if (abs(carried) > 0.005 && !spender) listOf("From ${monthBefore()}" to carried) else emptyList()) +
            (if (bills > 0) listOf("Card bills" to bills) else emptyList()) +
            (if (borrowed > 0) listOf("Borrowed" to borrowed) else emptyList()) +
            (if (repaid > 0) listOf("Repaid" to repaid) else emptyList()) +
            (if (received > 0) listOf("Received" to received) else emptyList()) +
            (if (sent > 0) listOf("Sent" to sent) else emptyList())
        val across = if (figures.size == 4) 2 else 3
        figures.chunked(across).forEachIndexed { row, part ->
            panel.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                if (row > 0) setPadding(0, dp(12), 0, 0)
                part.forEach { (label, v) ->
                    addView(column().apply {
                        val opens = if (label == "Earned") onEarned else null
                        addView(LinearLayout(this@MainActivity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            addView(Ui.text(this@MainActivity, label, 14f, if (opens != null) Ui.ACCENT else Ui.MUTED))
                            if (opens != null) addView(Ui.icon(this@MainActivity, R.drawable.ic_chevron_right, Ui.ACCENT, 16))
                        })
                        if (opens != null) {
                            isClickable = true
                            minimumHeight = dp(48)
                            background = Ui.pressable(this@MainActivity, 0, Ui.RADIUS)
                            contentDescription = "Earned ${Ui.money(v)}, tap to see where it came from"
                            setOnClickListener { opens() }
                        }
                        addView(Ui.amount(this@MainActivity, Ui.money(v), 17f).apply { typeface = Ui.MEDIUM; setPadding(0, dp(2), 0, 0) })
                    }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                }
                // A short last row keeps the columns above it
                repeat(across - part.size) { addView(View(this@MainActivity), LinearLayout.LayoutParams(0, 1, 1f)) }
            })
        }
        return panel
    }

    private fun monthBefore(): String =
        SimpleDateFormat("MMMM", Locale.getDefault()).format((month.clone() as Calendar).apply { add(Calendar.MONTH, -1) }.time)

    /** Every income entry behind "Earned", then money that came in without being earned. */
    private fun earnedDialog(j: JSONObject) {
        val a = j.optJSONArray("earnings") ?: return
        detailDialog("Earned", a, "Total earned", j.optDouble("income", 0.0)) { line ->
            val borrowed = j.optDouble("borrowed_in", 0.0)
            val received = j.optDouble("received", 0.0)
            val carried = j.optDouble("carried", 0.0)
            if (carried > 0.005) line("Left from ${monthBefore()}", "Carried over, not earned this month", carried)
            if (borrowed > 0) line("Borrowed", "To be repaid, not earned", borrowed)
            if (received > 0) line("Received from family", "Not earned", received)
        }
    }

    /** What was bought with a card this month. */
    private fun cardDialog(card: JSONObject, items: JSONArray) =
        detailDialog(Ui.short(card.optString("name")), items, "Spent", card.optDouble("spent"), showPayment = false) {}

    /** A month's entries behind one figure, newest first, and what they add up to. [more] adds lines under the total. */
    private fun detailDialog(title: String, items: JSONArray, totalLabel: String, total: Double, showPayment: Boolean = true,
                             more: (line: (String, String, Double) -> Unit) -> Unit) {
        val list = column().apply { setPadding(dp(24), dp(8), dp(24), 0) }
        fun line(name: String, detail: String, value: Double) = list.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(58)
            addView(column().apply {
                addView(Ui.text(this@MainActivity, name, 16f))
                addView(Ui.text(this@MainActivity, detail, 14f, Ui.MUTED).apply { setPadding(0, dp(2), 0, 0) })
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(12) })
            addView(Ui.amount(this@MainActivity, Ui.money(value), 16f).apply { typeface = Ui.MEDIUM })
        })
        for (i in 0 until items.length()) items.getJSONObject(i).let { e ->
            val name = e.optString("name")
            val tag = e.optString("category")
            val detail = listOfNotNull(
                Ui.short(tag).takeIf { name != tag }, // under a note, the tag it was filed with
                e.optString("short").takeIf { person == null },
                e.optString("payment").takeIf { showPayment },
                SimpleDateFormat("d MMMM", Locale.getDefault()).format(Date(e.optLong("ts"))))
            line(Ui.short(name), detail.filter { it.isNotEmpty() }.joinToString(", "), e.optDouble("amount"))
            list.addView(Ui.hairline(this))
        }
        list.addView(totalRow(totalLabel, total))
        more(::line)
        AlertDialog.Builder(this)
            .setTitle("$title in ${SimpleDateFormat("MMMM", Locale.getDefault()).format(month.time)}")
            .setView(ScrollView(this).apply { addView(list) })
            .setPositiveButton("Close", null)
            .show().also { Ui.dress(it) }
    }

    /** Everyday spending for each day of the month. Rent and bills are left out: they'd flatten the rest. */
    private fun dayPanel(days: List<Double>, today: Int, total: Double): View {
        val panel = Ui.panel(this).apply {
            setPadding(paddingLeft, dp(16), paddingRight, dp(14))
            (layoutParams as LinearLayout.LayoutParams).topMargin = dp(12)
        }
        panel.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(Ui.text(this@MainActivity, "Everyday spending", 15f, Ui.SOFT, bold = true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(Ui.amount(this@MainActivity, Ui.money(total), 15f).apply { typeface = Ui.MEDIUM })
        })
        val max = days.max().coerceAtLeast(1.0)
        val height = dp(72)
        val top = days.indexOf(days.max()) + 1
        panel.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            contentDescription = "Highest on day $top, ${Ui.money(days.max())}"
            days.forEachIndexed { i, v ->
                val h = if (v > 0) maxOf((height * v / max).toInt(), dp(4)) else dp(2)
                val color = when { i + 1 == today -> Ui.ACCENT; v > 0 -> Ui.MUTED; else -> Ui.LINE_STRONG }
                addView(View(this@MainActivity).apply { background = Ui.round(this@MainActivity, color, 2) },
                    LinearLayout.LayoutParams(0, h, 1f).apply { leftMargin = dp(1); rightMargin = dp(1) })
            }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, height).apply { topMargin = dp(14) })
        panel.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(Ui.text(this@MainActivity, "1", 12f, Ui.MUTED), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(Ui.text(this@MainActivity, "Most on the ${ordinal(top)}, ${Ui.money(days.max())}", 12f, Ui.MUTED))
            addView(Ui.text(this@MainActivity, "${days.size}", 12f, Ui.MUTED).apply { gravity = Gravity.END },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
        return panel
    }

    private fun ordinal(n: Int) = "$n" + when { n in 11..13 -> "th"; n % 10 == 1 -> "st"; n % 10 == 2 -> "nd"; n % 10 == 3 -> "rd"; else -> "th" }

    private class Line(val label: String, val value: Double, val icon: Int, val color: Int = Ui.NOTE_500)

    /** A headed panel of icon, label and amount rows. */
    private fun rows(holder: LinearLayout, heading: String, lines: List<Line>) {
        holder.addView(Ui.heading(this, heading))
        val panel = Ui.panel(this).also { holder.addView(it) }
        lines.forEachIndexed { i, l ->
            if (i > 0) panel.addView(insetLine())
            panel.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(58)
                addView(Ui.tile(this@MainActivity, l.icon, l.color))
                addView(Ui.text(this@MainActivity, l.label, 16f), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(Ui.amount(this@MainActivity, Ui.money(l.value), 16f).apply { typeface = Ui.MEDIUM })
            })
        }
    }

    /** Hairline that starts after the icon. */
    private fun insetLine() = Ui.hairline(this).apply { (layoutParams as LinearLayout.LayoutParams).leftMargin = dp(54) }

    private fun tapRow(label: String, onClick: () -> Unit) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(48)
        isClickable = true
        background = Ui.pressable(this@MainActivity, 0, Ui.RADIUS)
        setOnClickListener { onClick() }
        addView(Ui.text(this@MainActivity, label, 16f, Ui.ACCENT), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        addView(Ui.icon(this@MainActivity, R.drawable.ic_chevron_right, Ui.MUTED, 20))
    }

    /** Icon, name and amount over a thin bar. */
    private fun barRow(tag: String, value: String, frac: Double, color: Int): LinearLayout {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(9), 0, dp(9)) }
        row.addView(Ui.tile(this, Ui.tagIcon(tag), Ui.tagColor(tag)))
        val right = column()
        right.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(Ui.text(this@MainActivity, Ui.short(tag), 16f), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(Ui.amount(this@MainActivity, value, 16f).apply { typeface = Ui.MEDIUM })
        })
        val f = frac.coerceIn(0.0, 1.0).toFloat()
        right.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = Ui.round(this@MainActivity, Ui.RAISED, 3)
            addView(View(this@MainActivity).apply { background = Ui.round(this@MainActivity, color, 3) },
                LinearLayout.LayoutParams(0, dp(5), f))
            addView(View(this@MainActivity), LinearLayout.LayoutParams(0, dp(5), 1f - f))
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(5)).apply { topMargin = dp(7) })
        row.addView(right, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        return row
    }

    // --- Monthly limits -------------------------------------------------------

    private fun limits(holder: LinearLayout, budgets: JSONArray, spentBy: Map<String, Double>) {
        val admin = Prefs.isAdmin(this)
        if (budgets.length() == 0 && !admin) return
        holder.addView(Ui.heading(this, "Limits"))
        val panel = Ui.panel(this).also { holder.addView(it) }
        for (k in 0 until budgets.length()) {
            val b = budgets.getJSONObject(k)
            val name = b.optString("name")
            val limit = b.optDouble("limit")
            val used = spentBy[name] ?: 0.0
            val color = when { used > limit -> Ui.RED; used >= limit * 0.8 -> Ui.AMBER; else -> Ui.tagColor(name) }
            panel.addView(barRow(name, "${Ui.money(used)} of ${Ui.money(limit)}", used / limit, color).apply {
                if (admin) setOnClickListener { limitDialog(name, limit) }
            })
        }
        if (admin) panel.addView(tapRow("Set a limit") { limitDialog(null, 0.0) })
    }

    /** [tag] null: pick the tag as well. */
    private fun limitDialog(tag: String?, current: Double) {
        val form = column().apply { setPadding(dp(24), dp(8), dp(24), 0) }
        val tags = Prefs.expenseCategories(this) + Prefs.fixedCategories(this).filter { it != Prefs.REPAY_TAG }
        val pick = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, tags.map { Ui.short(it) })
            minimumHeight = dp(48)
        }
        if (tag == null) { form.addView(fieldLabel("Tag")); form.addView(pick) }
        form.addView(fieldLabel("Limit each month"))
        val amount = Ui.input(this, "₹", InputType.TYPE_CLASS_NUMBER, 20f).apply { if (current > 0) setText(current.toLong().toString()) }
        form.addView(amount)

        fun send(name: String, limit: Double, dlg: AlertDialog) = launch {
            Api.call(this@MainActivity, "budget_set", JSONObject().put("category", name).put("limit", limit))
            dlg.dismiss()
            showTab(MONTH, keepScroll = true)
        }
        val dlg = AlertDialog.Builder(this)
            .setTitle(if (tag == null) "Set a limit" else "${Ui.short(tag)} limit")
            .setView(form)
            .setPositiveButton("Save", null)
            .setNegativeButton("Cancel", null)
            .apply { if (tag != null) setNeutralButton("Remove", null) }
            .create()
        dlg.setOnShowListener {
            dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val v = amount.text.toString().toDoubleOrNull()
                if (v == null || v <= 0) { amount.error = "Enter an amount"; return@setOnClickListener }
                send(tag ?: tags[pick.selectedItemPosition], v, dlg)
            }
            if (tag != null) dlg.getButton(AlertDialog.BUTTON_NEUTRAL).apply {
                setTextColor(Ui.RED)
                setOnClickListener { send(tag, 0.0, dlg) }
            }
        }
        // Straight to typing the amount
        dlg.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dlg.show()
        Ui.dress(dlg)
        amount.requestFocus()
        amount.setSelection(amount.text.length)
    }

    // =========================================================================
    // Entries: tap = edit, hold = select
    // =========================================================================

    private var entriesSince = 0L // how far back "Load more" has gone; 0 = just the newest

    private fun entriesTab() {
        val holder = column()
        body.addView(holder)
        load("entries", "recent", JSONObject().put("since", entriesSince), ENTRIES, holder) { j -> fillEntries(holder, j) }
    }

    private fun fillEntries(holder: LinearLayout, j: JSONObject) {
            val sent = j.optJSONArray("entries") ?: JSONArray()
            Prefs.learnHabits(this, sent)
            val inSheet = (0 until sent.length()).map { sent.getJSONObject(it) }
                .filter { !Outbox.takenBack(this, it.optString("id")) }
            val ids = inSheet.map { it.optString("id") }.toSet()

            val waiting = Outbox.all(this).filter { it.optString("id") !in ids }
            if (waiting.isNotEmpty()) {
                holder.addView(Ui.heading(this, "Waiting to upload").apply { setTextColor(Ui.AMBER) })
                addEntries(holder, waiting) { e -> confirmTakeBack(e) }
            }
            if (inSheet.isEmpty() && waiting.isEmpty()) {
                holder.addView(Ui.text(this, "No entries yet.", 16f, Ui.MUTED).apply { setPadding(0, dp(32), 0, 0) })
            }
            picked?.retainAll(ids) // some may have been deleted on another phone
            renderPickBar(inSheet)
            if (inSheet.isNotEmpty()) holder.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(4), 0, dp(4), 0)
                addView(Ui.text(this@MainActivity, if (picked == null) "Tap an entry to edit it" else "Tap the ones you want", 14f, Ui.MUTED),
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(Ui.link(this@MainActivity, if (picked == null) "Select" else "Cancel") {
                    if (picked == null) pick(null) else stopPicking()
                })
            }, 0)
            inSheet.groupBy { dayName(it.optLong("ts")) }.forEach { (day, entries) ->
                val out = entries.filter { it.optString("type") in listOf("Expense", "Fixed") }.sumOf { it.optDouble("amount") }
                holder.addView(LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    addView(Ui.heading(this@MainActivity, day), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    if (out > 0) addView(Ui.heading(this@MainActivity, "${Ui.money(out)} spent").apply {
                        setTextColor(Ui.MUTED); typeface = Ui.REGULAR
                        setPadding(0, paddingTop, dp(4), paddingBottom)
                    })
                })
                addEntries(holder, entries, null)
            }
            val older = j.optLong("more")
            if (older > 0) {
                val button = Ui.button(this, "Load more", primary = false) {}
                button.setOnClickListener { loadOlder(older, button) }
                holder.addView(button, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { topMargin = dp(16) })
            }
    }

    /** Adds the rest of the month the next older entry is in. */
    private fun loadOlder(older: Long, button: TextView) {
        val since = Calendar.getInstance().apply {
            timeInMillis = older
            set(Calendar.DAY_OF_MONTH, 1)
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        button.isEnabled = false
        button.text = "Loading"
        launch({ msg ->
            button.isEnabled = true
            button.text = "Load more"
            toast(msg)
        }) {
            val j = Api.call(this@MainActivity, "recent", JSONObject().put("since", since))
            entriesSince = since
            Prefs.putCache(this@MainActivity, "entries", j)
            if (tab == ENTRIES) redrawEntries()
        }
    }

    /** Starts selecting if needed, and adds or removes one entry. */
    private fun pick(id: String?) {
        val p = picked ?: LinkedHashSet<String>().also { picked = it }
        if (id != null && !p.add(id)) p.remove(id)
        redrawEntries()
    }

    private fun stopPicking() {
        picked = null
        redrawEntries()
    }

    /** Draws the entries again from the last reply, without asking the sheet. */
    private fun redrawEntries() {
        val holder = body.getChildAt(0) as? LinearLayout ?: return
        val saved = Prefs.cached(this, "entries") ?: return
        val y = scroller.scrollY
        holder.removeAllViews()
        fillEntries(holder, saved)
        scroller.post { scroller.scrollTo(0, y) }
    }

    /** While selecting, the bottom bar is the count with Edit (for one) and Delete. */
    private fun renderPickBar(entries: List<JSONObject>) {
        val p = picked
        nav.visibility = if (p == null) View.VISIBLE else View.GONE
        pickBar.visibility = if (p == null) View.GONE else View.VISIBLE
        pickBar.removeAllViews()
        if (p == null) return
        val chosen = entries.filter { it.optString("id") in p }
        pickBar.addView(Ui.text(this, if (p.isEmpty()) "None selected" else "${p.size} selected", 16f),
            LinearLayout.LayoutParams(0, dp(52), 1f))
        (pickBar.getChildAt(0) as TextView).gravity = Gravity.CENTER_VERTICAL
        if (chosen.size == 1) pickBar.addView(Ui.button(this, "Edit", primary = false) { editDialog(chosen[0]) },
            LinearLayout.LayoutParams(dp(92), dp(52)).apply { rightMargin = dp(8) })
        if (chosen.isNotEmpty()) pickBar.addView(Ui.button(this, "Delete", primary = false) { confirmDeleteAll(chosen) }
            .apply { setTextColor(Ui.RED) }, LinearLayout.LayoutParams(dp(104), dp(52)))
    }

    private fun confirmDeleteAll(entries: List<JSONObject>) {
        if (entries.size == 1) { confirmDelete(entries[0], null); return }
        AlertDialog.Builder(this)
            .setTitle("Delete ${entries.size} entries?")
            .setMessage(entries.take(5).joinToString("\n") { "${titleOf(it)}, ${Ui.money(it.optDouble("amount"))}" } +
                (if (entries.size > 5) "\nand ${entries.size - 5} more" else "") +
                "\n\nThey will be removed from the sheet and can't be brought back.")
            .setPositiveButton("Delete") { _, _ ->
                launch {
                    Api.call(this@MainActivity, "delete_many", JSONObject().put("ids", JSONArray(entries.map { it.optString("id") })))
                    picked = null
                    Api.refreshLists(this@MainActivity)
                    toast("${entries.size} deleted")
                    showTab(ENTRIES, keepScroll = true)
                }
            }
            .setNegativeButton("Keep", null)
            .show().also { Ui.dress(it); it.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(Ui.RED) }
    }

    private fun dayName(ts: Long): String {
        val c = Calendar.getInstance()
        fun same(t: Calendar) = Calendar.getInstance().apply { timeInMillis = ts }.let {
            it.get(Calendar.YEAR) == t.get(Calendar.YEAR) && it.get(Calendar.DAY_OF_YEAR) == t.get(Calendar.DAY_OF_YEAR)
        }
        if (same(c)) return "Today"
        c.add(Calendar.DAY_OF_YEAR, -1)
        if (same(c)) return "Yesterday"
        return SimpleDateFormat("EEEE d MMMM", Locale.getDefault()).format(Date(ts))
    }

    private fun addEntries(holder: LinearLayout, entries: List<JSONObject>, onTap: ((JSONObject) -> Unit)?) {
        val panel = Ui.panel(this).also { holder.addView(it) }
        entries.forEachIndexed { i, e ->
            if (i > 0) panel.addView(insetLine())
            panel.addView(entryRow(e, onTap))
        }
    }

    /** What the entry is called: its note, or its tag. */
    private fun titleOf(e: JSONObject): String {
        val tag = Ui.short(e.optString("category"))
        val note = e.optString("note")
        return when {
            gotSent(e) -> "Received from ${e.optString("short")}"
            e.optString("type") == "Sent" -> "Sent to ${e.optString("to").ifEmpty { Prefs.familyName(this, note) }}"
            note.isNotEmpty() && e.optString("type") == "Borrowed" -> "Borrowed from $note"
            note.isNotEmpty() && e.optString("type") == "Repayment" -> "Repaid $note"
            note.isNotEmpty() -> note
            e.optString("type") == "Transfer" -> "$tag bill paid"
            else -> tag
        }
    }

    /** Money another family member sent to me. */
    private fun gotSent(e: JSONObject) =
        e.optString("type") == "Sent" && e.has("email") && e.optString("note").equals(Prefs.email(this), ignoreCase = true)

    /** Runs [then] for an entry this person may change; otherwise says who can. */
    private fun ifMine(e: JSONObject, then: () -> Unit) {
        if (Prefs.isAdmin(this) || e.optString("email") == Prefs.email(this)) then()
        else toast("Only ${e.optString("short")} or the admin can change this")
    }

    private fun entryRow(e: JSONObject, onTap: ((JSONObject) -> Unit)?): View {
        val type = e.optString("type")
        val cameIn = type == "Income" || type == "Borrowed" || gotSent(e)
        val id = e.optString("id")
        val chosen = onTap == null && picked?.contains(id) == true
        // Borrowed money that has all been given back
        val settled = type == "Borrowed" && e.has("left") && e.optDouble("left") <= 0.005
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(60)
            setPadding(0, dp(9), 0, dp(9))
            background = Ui.pressable(this@MainActivity, 0, Ui.RADIUS)
            isClickable = true
            setOnClickListener { if (onTap != null) onTap(e) else ifMine(e) { if (picked != null) pick(id) else editDialog(e) } }
            if (onTap == null) setOnLongClickListener { ifMine(e) { Ui.vibrate(this@MainActivity, 30); pick(id) }; true }
            isSelected = chosen
        }
        val meta = mutableListOf<String>()
        if (e.optString("note").isNotEmpty() && type !in listOf("Borrowed", "Repayment", "Sent")) meta += Ui.short(e.optString("category"))
        meta += Ui.short(e.optString("payment"))
        when (type) {
            "Transfer" -> meta += "not spending"
            "Sent" -> if (!gotSent(e)) meta += "not spending"
            "Borrowed" -> meta += if (settled) "fully repaid" else if (e.has("left")) "${Ui.money(e.optDouble("left"))} left to repay" else "owed back"
            "Savings" -> meta += "put away"
        }
        if (e.has("email") && e.optString("email") != Prefs.email(this) && !gotSent(e)) meta += e.optString("short").ifEmpty { e.optString("user").substringBefore(' ') }
        meta += SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date(e.optLong("ts")))

        if (chosen) row.addView(Ui.tile(this, R.drawable.ic_check, Ui.ACCENT))
        else if (type == "Sent") row.addView(Ui.tile(this, R.drawable.tag_person,
            Ui.byName(if (gotSent(e)) e.optString("short") else e.optString("to").ifEmpty { Prefs.familyName(this, e.optString("note")) })))
        else row.addView(Ui.tile(this, if (type == "Transfer") R.drawable.tag_card else Ui.tagIcon(e.optString("category")),
            Ui.tagColor(e.optString("category"))))
        val left = column()
        left.addView(Ui.text(this, titleOf(e), 16f, if (settled) Ui.MUTED else Ui.TEXT).apply { if (settled) strike(this) })
        left.addView(Ui.text(this, meta.filter { it.isNotEmpty() }.joinToString(", "), 14f, Ui.MUTED).apply { setPadding(0, dp(2), 0, 0) })
        row.addView(left, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(12) })
        row.addView(Ui.amount(this, Ui.money(e.optDouble("amount"), sign = cameIn), 16f, when {
            settled -> Ui.MUTED
            cameIn -> Ui.GREEN
            type == "Transfer" || type == "Sent" -> Ui.MUTED
            else -> Ui.TEXT
        }).apply { typeface = Ui.MEDIUM; if (settled) strike(this) })
        return row
    }

    /** An entry that hasn't reached the sheet yet can only be taken back. */
    private fun confirmTakeBack(e: JSONObject) {
        AlertDialog.Builder(this)
            .setTitle("Remove this entry?")
            .setMessage("${titleOf(e)}, ${Ui.money(e.optDouble("amount"))}. It hasn't reached the sheet yet.")
            .setPositiveButton("Remove") { _, _ -> UploadWorker.undo(this, e.optString("id")) } // the outbox listener redraws
            .setNegativeButton("Keep", null)
            .show().also { Ui.dress(it) }
    }

    private fun confirmDelete(e: JSONObject, parent: AlertDialog?) {
        AlertDialog.Builder(this)
            .setTitle("Delete this entry?")
            .setMessage("${titleOf(e)}, ${Ui.money(e.optDouble("amount"))}. It will be removed from the sheet and can't be brought back.")
            .setPositiveButton("Delete") { _, _ ->
                launch {
                    Api.call(this@MainActivity, "delete", JSONObject().put("id", e.optString("id")))
                    parent?.dismiss()
                    picked = null
                    Api.refreshLists(this@MainActivity)
                    toast("Deleted")
                    showTab(ENTRIES, keepScroll = true)
                }
            }
            .setNegativeButton("Keep", null)
            .show().also { Ui.dress(it); it.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(Ui.RED) }
    }

    private fun fieldLabel(t: String) = Ui.text(this, t, 14f, Ui.MUTED).apply { setPadding(0, dp(16), 0, dp(6)) }

    private fun editDialog(e: JSONObject) {
        // One list of (section, tag) across all sections; the current tag is kept even if it
        // was removed from the Lists tab. The server re-derives Borrowed / Repayment from the tag.
        // For money sent to family the "tag" is the email it went to.
        val curType = e.optString("type").ifEmpty { "Expense" }
        val curCat = e.optString(if (curType == "Sent") "note" else "category")
        val section = when (curType) { "Borrowed" -> "Income"; "Repayment" -> "Fixed"; else -> curType }
        val cards = Prefs.cards(this)
        val options = mutableListOf<Pair<String, String>>()
        Prefs.expenseCategories(this).forEach { options.add("Expense" to it) }
        Prefs.incomeCategories(this).forEach { options.add("Income" to it) }
        Prefs.savingsCategories(this).forEach { options.add("Savings" to it) }
        Prefs.fixedCategories(this).filter { it !in cards }.forEach { options.add("Fixed" to it) }
        cards.forEach { options.add("Transfer" to it) }
        Prefs.family(this).filter { it.first != e.optString("email") }.forEach { options.add("Sent" to it.first) }
        if ((section to curCat) !in options) options.add(section to curCat)
        val labels = options.map { (t, c) ->
            when (t) {
                "Income" -> "$c (came in)"; "Savings" -> "$c (put away)"
                "Transfer" -> "$c bill"; "Sent" -> "Sent to ${Prefs.familyName(this, c)}"; else -> c
            }
        }
        val curPay = e.optString("payment")
        val pays = (Prefs.payments(this).filter { it != "Card" } + cards).let { if (curPay.isEmpty() || curPay in it) it else it + curPay }

        val form = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(8), dp(24), 0) }
        form.addView(fieldLabel("Amount"))
        val amount = Ui.input(this, "0", InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL, 20f).apply {
            val a = e.optDouble("amount")
            setText(if (a % 1.0 == 0.0) a.toLong().toString() else a.toString())
        }
        form.addView(amount)
        form.addView(fieldLabel("Tag"))
        val cat = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, labels)
            setSelection(options.indexOf(section to curCat).coerceAtLeast(0))
            minimumHeight = dp(50)
        }
        form.addView(cat)
        val noteLabel = fieldLabel("Note")
        form.addView(noteLabel)
        val note = Ui.input(this, "Optional", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES).apply {
            if (curType != "Sent") setText(e.optString("note"))
        }
        form.addView(note)
        cat.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                val sent = options[pos].first == "Sent" // the note is who it went to
                noteLabel.visibility = if (sent) View.GONE else View.VISIBLE
                note.visibility = noteLabel.visibility
                noteLabel.text = when (options[pos].second) { Prefs.BORROW_TAG -> "Borrowed from"; Prefs.REPAY_TAG -> "Repaid to"; else -> "Note" }
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        form.addView(fieldLabel("Paid with"))
        val pay = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, pays)
            setSelection(pays.indexOf(curPay).coerceAtLeast(0))
            minimumHeight = dp(50)
        }
        form.addView(pay)

        val dlg = AlertDialog.Builder(this)
            .setTitle("Edit entry")
            .setView(ScrollView(this).apply { addView(form) })
            .setPositiveButton("Save", null)
            .setNeutralButton("Delete", null)
            .setNegativeButton("Cancel", null)
            .create()
        dlg.setOnShowListener {
            dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val value = amount.text.toString().trim().toDoubleOrNull()
                if (value == null || value <= 0) { amount.error = "Enter an amount"; return@setOnClickListener }
                val (newType, category) = options[cat.selectedItemPosition]
                launch {
                    Api.call(this@MainActivity, "update", JSONObject()
                        .put("id", e.optString("id"))
                        .put("amount", value)
                        .put("type", newType)
                        .put("category", if (newType == "Sent") Prefs.SENT_TAG else category)
                        .put("note", if (newType == "Sent") category else note.text.toString().trim())
                        .put("payment", pay.selectedItem as String))
                    dlg.dismiss()
                    picked = null
                    Api.refreshLists(this@MainActivity) // who is still owed may have changed
                    toast("Updated")
                    showTab(ENTRIES, keepScroll = true)
                }
            }
            dlg.getButton(AlertDialog.BUTTON_NEUTRAL).apply {
                setTextColor(Ui.RED)
                setOnClickListener { confirmDelete(e, dlg) }
            }
        }
        dlg.show()
        Ui.dress(dlg)
    }

    // =========================================================================
    // Settings
    // =========================================================================

    private fun settingsTab() {
        // Shake
        var panel = Ui.panel(this).also { body.addView(it) }
        panel.addView(Switch(this).apply {
            text = "Shake to add"
            textSize = 16f
            setTextColor(Ui.TEXT)
            typeface = Ui.REGULAR
            minHeight = dp(52)
            isChecked = Prefs.shakeEnabled(this@MainActivity)
            setOnCheckedChangeListener { _, on ->
                Prefs.setShakeEnabled(this@MainActivity, on)
                if (on) ShakeService.start(this@MainActivity) else ShakeService.stop(this@MainActivity)
            }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        panel.addView(Ui.text(this, "Three quick, firm shakes with the screen on.", 14f, Ui.MUTED).apply { setPadding(0, 0, 0, dp(12)) })

        // Permissions
        body.addView(Ui.heading(this, "Permissions"))
        panel = Ui.panel(this).also { body.addView(it) }
        panel.addView(permRow("Display over other apps", "Lets a shake open the add sheet", Settings.canDrawOverlays(this)) {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        })
        if (Build.VERSION.SDK_INT >= 33) {
            panel.addView(Ui.hairline(this))
            panel.addView(permRow("Notifications", "Add shortcut and the monthly recap",
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) { askNotificationPermission() })
        }
        panel.addView(Ui.hairline(this))
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        panel.addView(permRow("Run in the background", "Keeps shake working when the app is closed", pm.isIgnoringBatteryOptimizations(packageName)) {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).setData(Uri.parse("package:$packageName")))
        })

        if (Prefs.isAdmin(this)) familySection()

        // Version
        body.addView(Ui.heading(this, "App"))
        panel = Ui.panel(this).also { body.addView(it) }
        panel.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(Ui.text(this@MainActivity, "Build ${Updater.currentBuild(this@MainActivity)}", 16f),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(Ui.link(this@MainActivity, "Check for update") { Updater.check(this@MainActivity, scope, manual = true) })
        })

        // Account
        body.addView(Ui.heading(this, "Account"))
        panel = Ui.panel(this).also { body.addView(it) }
        panel.addView(Ui.text(this, Prefs.name(this), 16f).apply { setPadding(0, dp(10), 0, 0) })
        panel.addView(Ui.text(this, Prefs.email(this), 14f, Ui.MUTED).apply { setPadding(0, 0, 0, dp(14)) })
        panel.addView(Ui.button(this, "Sign out", primary = false) {
            AlertDialog.Builder(this)
                .setTitle("Sign out?")
                .setMessage("Entries still waiting stay on this phone and upload after you sign in again.")
                .setPositiveButton("Sign out") { _, _ ->
                    scope.launch {
                        GoogleAuth.signOut(this@MainActivity)
                        ShakeService.stop(this@MainActivity)
                        render()
                    }
                }
                .setNegativeButton("Cancel", null)
                .show().also { Ui.dress(it) }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply { bottomMargin = dp(10) })
    }

    /** One permission: what it's for, and "On" or a tap to allow it. */
    private fun permRow(title: String, hint: String, done: Boolean, onClick: () -> Unit) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(60)
        setPadding(0, dp(8), 0, dp(8))
        if (!done) {
            background = Ui.pressable(this@MainActivity, 0, Ui.RADIUS)
            setOnClickListener { onClick() }
        }
        addView(column().apply {
            addView(Ui.text(this@MainActivity, title, 16f))
            addView(Ui.text(this@MainActivity, hint, 14f, Ui.MUTED))
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        addView(Ui.text(this@MainActivity, if (done) "On" else "Allow", 15f, if (done) Ui.MUTED else Ui.AMBER))
    }

    private fun familySection() {
        body.addView(Ui.heading(this, "Family"))
        val panel = Ui.panel(this).also { body.addView(it) }
        panel.addView(Ui.text(this, "Only these Google accounts can sign in. Tap one to give it a nickname.", 14f, Ui.MUTED).apply { setPadding(0, dp(10), 0, 0) })
        val list = column()
        list.addView(Ui.text(this, "Loading…", 15f, Ui.MUTED).apply { setPadding(0, dp(12), 0, dp(12)) })
        panel.addView(list)

        val addRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(8), 0, dp(10)) }
        val email = Ui.input(this, "name@gmail.com", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS)
        addRow.addView(email, LinearLayout.LayoutParams(0, dp(48), 1f).apply { rightMargin = dp(8) })
        addRow.addView(Ui.button(this, "Add", primary = false) {
            val v = email.text.toString().trim()
            if (v.isEmpty()) return@button
            launch {
                val j = Api.call(this@MainActivity, "member_add", JSONObject().put("email", v))
                email.setText("")
                fillMembers(list, j)
                toast("$v can now sign in")
            }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)))
        panel.addView(addRow)

        launch({ msg ->
            list.removeAllViews()
            list.addView(Ui.text(this, msg, 15f, Ui.MUTED).apply { setPadding(0, dp(12), 0, dp(12)) })
        }) { fillMembers(list, Api.call(this@MainActivity, "members")) }
    }

    private fun fillMembers(list: LinearLayout, j: JSONObject) {
        list.removeAllViews()
        val admin = j.optString("admin")
        val arr = j.optJSONArray("members") ?: JSONArray()
        for (k in 0 until arr.length()) {
            val m = arr.getString(k)
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(48)
            }
            val nick = j.optJSONObject("nicknames")?.optString(m).orEmpty()
            row.addView(column().apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(56)
                background = Ui.pressable(this@MainActivity, 0, Ui.RADIUS)
                contentDescription = "Nickname for $m"
                setOnClickListener { nicknameDialog(m, nick, list) }
                if (nick.isNotEmpty()) addView(Ui.text(this@MainActivity, nick, 16f))
                addView(Ui.text(this@MainActivity, m, if (nick.isEmpty()) 15f else 14f, if (nick.isEmpty()) Ui.TEXT else Ui.MUTED))
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (m == admin) {
                row.addView(Ui.text(this, "Admin", 14f, Ui.MUTED))
            } else {
                row.addView(Ui.text(this, "Remove", 14f, Ui.RED).apply {
                    setPadding(dp(12), dp(14), 0, dp(14))
                    setOnClickListener {
                        AlertDialog.Builder(this@MainActivity)
                            .setTitle("Remove $m?")
                            .setMessage("They will be signed out and can't add entries. Their past entries stay in the sheet.")
                            .setPositiveButton("Remove") { _, _ ->
                                launch { fillMembers(list, Api.call(this@MainActivity, "member_remove", JSONObject().put("email", m))) }
                            }
                            .setNegativeButton("Cancel", null)
                            .show().also { Ui.dress(it) }
                    }
                })
            }
            list.addView(row)
        }
    }

    private fun nicknameDialog(email: String, current: String, list: LinearLayout) {
        val input = Ui.input(this, "Nickname", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS, 18f).apply {
            filters = arrayOf(android.text.InputFilter.LengthFilter(24))
            setText(current)
            setSelection(text.length)
        }
        val form = column().apply {
            setPadding(dp(24), dp(4), dp(24), 0)
            addView(Ui.text(this@MainActivity, email, 14f, Ui.MUTED).apply { setPadding(0, 0, 0, dp(12)) })
            addView(input)
        }
        fun send(nick: String, dlg: AlertDialog) = launch {
            val j = Api.call(this@MainActivity, "nickname_set", JSONObject().put("email", email).put("nickname", nick))
            dlg.dismiss()
            Api.refreshLists(this@MainActivity) // the admin's own name may have changed
            fillMembers(list, j)
        }
        val dlg = AlertDialog.Builder(this)
            .setTitle("Nickname")
            .setView(form)
            .setPositiveButton("Save", null)
            .setNegativeButton("Cancel", null)
            .apply { if (current.isNotEmpty()) setNeutralButton("Remove", null) }
            .create()
        dlg.setOnShowListener {
            dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val v = input.text.toString().trim()
                if (v.isEmpty()) input.error = "Enter a nickname" else send(v, dlg)
            }
            if (current.isNotEmpty()) dlg.getButton(AlertDialog.BUTTON_NEUTRAL).apply {
                setTextColor(Ui.RED)
                setOnClickListener { send("", dlg) }
            }
        }
        dlg.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dlg.show()
        Ui.dress(dlg)
        input.requestFocus()
    }

    private fun askNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
    }

    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()

    private companion object {
        const val MONTH = 0
        const val ENTRIES = 1
        const val SETTINGS = 2
        const val WATCH_MS = 4000L
    }
}
