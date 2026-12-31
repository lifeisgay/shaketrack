package com.example.expensetracker

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.*

/**
 * Quick-add sheet (opened by a shake, the notification, the tile or Add).
 * Type the amount, tap a tag: it's saved, and the sheet is ready for the next one.
 * Done, Back or a tap outside closes it.
 *
 *  Payment: GPay, Cash, Card (Card reveals the user's cards; the specific card is stored)
 *  Spent on: everyday tags, the ones usual for this time of day first ("Things bought" asks what)
 *  Came in ("Income" asks what it is, "Borrowed" lists who you borrowed from before), Put away
 *  Send to family: one tap on a name moves the money to them
 *  Rent, bills, card bills: one row that opens the rarely used tags ("Loan repaid" asks who to)
 */
class ExpenseActivity : Activity() {

    private fun dp(v: Int) = Ui.dp(this, v)

    private class Added(val id: String, val amount: Double, val type: String, val category: String, val note: String, val ts: Long)

    /** Saved since the sheet opened, for the count and Undo. */
    private val added = ArrayList<Added>()

    /** "GPay", "Cash" or a card name such as "ICICI card". */
    private var payment = "GPay"
    private var cards = listOf<String>()
    private lateinit var status: TextView
    private lateinit var closeHolder: FrameLayout
    private lateinit var lastRow: LinearLayout
    private lateinit var lastText: TextView
    private lateinit var scroll: ScrollView
    private lateinit var payRow: LinearLayout
    private lateinit var cardRow: LinearLayout
    private lateinit var amountInput: EditText
    private lateinit var fixedPanel: LinearLayout
    private lateinit var fixedToggle: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Ui.loadFonts(this)
        if (Build.VERSION.SDK_INT >= 27) setShowWhenLocked(true)
        if (!Prefs.isSignedIn(this)) {
            Toast.makeText(this, "Open ShakeTrack and sign in with Google first", Toast.LENGTH_LONG).show()
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            finish()
            return
        }
        Api.refreshLists(this)

        cards = Prefs.cards(this)
        payment = Prefs.lastPayment(this).ifEmpty { "GPay" }
        if (payment == "Card") payment = cards.firstOrNull() ?: "GPay"
        val plain = Prefs.payments(this).filter { it != "Card" && it !in cards }

        val sheet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(24))
            isClickable = true // taps on the sheet don't reach the scrim
            background = android.graphics.drawable.GradientDrawable().apply {
                val r = dp(24).toFloat()
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                setColor(Ui.SURFACE)
            }
        }

        // Who is logging, or how many are in so far; close / Done
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        status = Ui.text(this, "", 15f, Ui.MUTED)
        closeHolder = FrameLayout(this)
        top.addView(status, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        top.addView(closeHolder)
        sheet.addView(top)

        // Big amount
        val amountRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        amountRow.setPadding(dp(18), dp(6), dp(18), dp(6))
        amountRow.background = Ui.round(this, Ui.BG, Ui.PANEL_RADIUS)
        amountRow.addView(Ui.text(this, "₹", 32f, Ui.MUTED).apply { setPadding(0, 0, dp(6), 0) })
        amountInput = EditText(this).apply {
            hint = "0"
            setHintTextColor(Ui.FAINT)
            setTextColor(Ui.TEXT)
            textSize = 42f
            typeface = Ui.BOLD
            fontFeatureSettings = "tnum"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            background = null
            setPadding(0, 0, 0, 0)
            setSingleLine()
        }
        amountRow.addView(amountInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        sheet.addView(amountRow)

        // The entry just saved, with Undo
        lastText = Ui.text(this, "", 15f, Ui.SOFT).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        lastRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            addView(lastText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(Ui.link(this@ExpenseActivity, "Undo") { undo() }.apply { setPadding(dp(14), 0, dp(4), 0) })
        }
        sheet.addView(lastRow)
        renderAdded()

        // Payment: GPay, Cash, Card, and the cards when Card is chosen
        payRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        cardRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        sheet.addView(payRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) })
        sheet.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(cardRow)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
        renderPayments(plain)

        val cardSet = cards.toSet()
        sheet.addView(section("Spent on"))
        sheet.addView(tagGrid(Prefs.byUsage(this, Prefs.expenseCategories(this)), "Expense"))

        val incTags = Prefs.incomeCategories(this)
        if (incTags.isNotEmpty()) {
            sheet.addView(section("Came in"))
            sheet.addView(tagGrid(incTags, "Income"))
        }

        val savTags = Prefs.savingsCategories(this)
        if (savTags.isNotEmpty()) {
            sheet.addView(section("Put away"))
            sheet.addView(tagGrid(savTags, "Savings"))
        }

        val others = Prefs.family(this).map { it.first }.filter { it != Prefs.email(this) }
        if (others.isNotEmpty()) {
            sheet.addView(section("Send to family"))
            sheet.addView(tagGrid(others, "Sent"))
        }

        fixedPanel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        fixedPanel.addView(tagGrid(Prefs.fixedCategories(this).filter { it !in cardSet }, "Fixed"))
        if (cards.isNotEmpty()) {
            fixedPanel.addView(section("Card bill paid"))
            fixedPanel.addView(tagGrid(cards, "Transfer"))
        }
        fixedToggle = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(52)
            background = Ui.pressable(this@ExpenseActivity, 0, Ui.RADIUS)
            isClickable = true
            addView(Ui.text(this@ExpenseActivity, "Rent, bills, card bills", 16f),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(Ui.icon(this@ExpenseActivity, R.drawable.ic_chevron_right, Ui.MUTED, 20))
            setOnClickListener { toggleFixed() }
        }
        sheet.addView(Ui.hairline(this).apply { (layoutParams as LinearLayout.LayoutParams).topMargin = dp(18) })
        sheet.addView(fixedToggle)
        sheet.addView(fixedPanel)

        // Full-screen translucent layer: dim scrim (tap to close) with the sheet at the bottom.
        // Being full-screen, adjustResize shrinks it above the keyboard and the sheet scrolls.
        scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(sheet)
        }
        val root = FrameLayout(this).apply {
            setBackgroundColor(0x99000000.toInt())
            isClickable = true
            setOnClickListener { finish() }
            addView(scroll, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        }
        setContentView(root)
        window.setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        )
        amountInput.requestFocus()
    }

    private fun section(title: String) = Ui.heading(this, title).apply { setPadding(0, dp(18), 0, dp(6)) }

    private fun toggleFixed() {
        val open = fixedPanel.visibility != View.VISIBLE
        fixedPanel.visibility = if (open) View.VISIBLE else View.GONE
        fixedToggle.getChildAt(1).rotation = if (open) 90f else 0f
        if (open) scroll.post { scroll.smoothScrollTo(0, fixedToggle.top - dp(12)) }
    }

    private fun renderPayments(plain: List<String>) {
        val onCard = payment in cards
        payRow.removeAllViews()
        val options = plain + (if (cards.isNotEmpty()) listOf("Card") else emptyList())
        options.forEachIndexed { i, name ->
            val selected = if (name == "Card") onCard else payment == name
            payRow.addView(Ui.chip(this, name, selected) {
                Ui.vibrate(this, 20)
                payment = if (name == "Card") (Prefs.lastCard(this).takeIf { it in cards } ?: cards.first()) else name
                Prefs.setLastPayment(this, payment)
                renderPayments(plain)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { if (i > 0) leftMargin = dp(8) })
        }
        cardRow.removeAllViews()
        (cardRow.parent as View).visibility = if (onCard) View.VISIBLE else View.GONE
        if (onCard) cards.forEachIndexed { i, card ->
            cardRow.addView(Ui.chip(this, Ui.short(card), payment == card) {
                Ui.vibrate(this, 20)
                payment = card
                Prefs.setLastPayment(this, card)
                Prefs.setLastCard(this, card)
                renderPayments(plain)
            }.apply { textSize = 14f },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { if (i > 0) leftMargin = dp(8) })
        }
    }

    /** One-tap tags. [type]: Expense, Income, Savings, Fixed, Transfer (card bill) or Sent (the tags are family emails). */
    private fun tagGrid(tags: List<String>, type: String): GridLayout {
        val grid = GridLayout(this).apply { columnCount = 3 }
        val gap = dp(4)
        tags.forEach { tag ->
            val btn = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                minimumHeight = dp(68)
                setPadding(dp(4), dp(10), dp(4), dp(8))
                background = Ui.pressable(this@ExpenseActivity, Ui.RAISED, 14)
                isClickable = true
                setOnClickListener {
                    when {
                        type == "Sent" -> save(type, Prefs.SENT_TAG, tag)
                        type == "Expense" && tag.equals(Prefs.THINGS_TAG, ignoreCase = true) ->
                            ask("What did you buy?", "Phone charger", "") { save(type, tag, it) }
                        type == "Income" && tag.equals(Prefs.INCOME_TAG, ignoreCase = true) ->
                            ask("What is this income?", "Salary, bonus, rent", "") { save(type, tag, it) }
                        tag.equals(Prefs.BORROW_TAG, ignoreCase = true) ->
                            askWhoLent { save(type, tag, it) }
                        tag.equals(Prefs.REPAY_TAG, ignoreCase = true) -> askWhoWasRepaid { save(type, tag, it) }
                        else -> save(type, tag, "")
                    }
                }
                val name = if (type == "Sent") Prefs.familyName(this@ExpenseActivity, tag) else Ui.short(tag)
                addView(when (type) {
                    "Transfer" -> Ui.icon(this@ExpenseActivity, R.drawable.tag_card, Ui.tagColor(tag), 24)
                    "Sent" -> Ui.icon(this@ExpenseActivity, R.drawable.tag_person, Ui.byName(name), 24)
                    else -> Ui.icon(this@ExpenseActivity, Ui.tagIcon(tag), Ui.tagColor(tag), 24)
                })
                if (type == "Sent") contentDescription = "Send to $name"
                addView(Ui.text(this@ExpenseActivity, name, 14f).apply {
                    gravity = Gravity.CENTER
                    maxLines = 2
                    setPadding(0, dp(5), 0, 0)
                })
            }
            grid.addView(btn, GridLayout.LayoutParams().apply {
                width = 0
                columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                setGravity(Gravity.FILL) // same height as a two-line neighbour in the row
                setMargins(gap, gap, gap, gap)
            })
        }
        // Keep the column width when there are fewer than three tags
        repeat((3 - tags.size).coerceAtLeast(0)) {
            grid.addView(View(this), GridLayout.LayoutParams().apply {
                width = 0; height = 1
                columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                setMargins(gap, gap, gap, gap)
            })
        }
        grid.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = -gap; rightMargin = -gap
        }
        return grid
    }

    /** Asks one thing about the entry before saving it. A non-empty [required] is the message when it's left blank. */
    private fun ask(title: String, hint: String, required: String, onSave: (String) -> Unit) {
        if (!hasAmount()) return
        val input = Ui.input(this, hint, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES, 18f)
        input.imeOptions = EditorInfo.IME_ACTION_DONE
        val form = FrameLayout(this).apply { setPadding(dp(24), dp(12), dp(24), 0); addView(input) }
        val dlg = AlertDialog.Builder(this)
            .setTitle(title)
            .setView(form)
            .setPositiveButton("Save", null)
            .setNegativeButton("Cancel", null)
            .create()
        fun done() {
            val t = input.text.toString().trim()
            if (t.isEmpty() && required.isNotEmpty()) { input.error = required; return }
            dlg.dismiss()
            onSave(t)
        }
        input.setOnEditorActionListener { _, _, _ -> done(); true }
        dlg.setOnShowListener { dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { done() } }
        dlg.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dlg.show()
        Ui.dress(dlg)
        input.requestFocus()
    }

    /** Lists everyone borrowed from before, repaid or not; picking one adds this to what they're owed. */
    private fun askWhoLent(onSave: (String) -> Unit) {
        val title = "Who did you borrow from?"
        askPerson(title, Prefs.lenders(this).filter { it.first.isNotEmpty() }, "Someone new",
            { ask(title, "Name", "Enter their name", onSave) }) { name, _ -> onSave(name) }
    }

    /** Lists everyone still owed money, with what's left; picking one saves the repayment. */
    private fun askWhoWasRepaid(onSave: (String) -> Unit) {
        val title = "Who did you repay?"
        askPerson(title, Prefs.owed(this), "Someone else",
            { ask(title, "Name", "Enter their name", onSave) }) { name, left ->
            val value = amountInput.text.toString().trim().toDouble()
            if (value <= left + 0.005) onSave(name)
            else AlertDialog.Builder(this)
                .setTitle("That's more than you owe")
                .setMessage("${Ui.money(left)} is left for ${name.ifEmpty { "this loan" }}. Save ${Ui.money(value)} anyway?")
                .setPositiveButton("Save") { _, _ -> onSave(name) }
                .setNegativeButton("Cancel", null)
                .show().also { Ui.dress(it) }
        }
    }

    /** A list of [people] and what each is owed, ending with [other] for a name that isn't there. */
    private fun askPerson(title: String, people: List<Pair<String, Double>>, other: String,
                          onOther: () -> Unit, onPick: (String, Double) -> Unit) {
        if (!hasAmount()) return
        if (people.isEmpty()) { onOther(); return }
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(8), dp(12), 0) }
        val dlg = AlertDialog.Builder(this)
            .setTitle(title)
            .setView(ScrollView(this).apply { addView(list) })
            .setNegativeButton("Cancel", null)
            .create()
        fun row(label: String, left: String, onClick: () -> Unit) = list.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(54)
            setPadding(dp(12), 0, dp(12), 0)
            background = Ui.pressable(this@ExpenseActivity, 0, Ui.RADIUS)
            isClickable = true
            setOnClickListener { dlg.dismiss(); onClick() }
            addView(Ui.text(this@ExpenseActivity, label, 16f), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(Ui.amount(this@ExpenseActivity, left, 15f, Ui.MUTED))
        })
        people.forEach { (name, left) ->
            row(name.ifEmpty { "No name" }, if (left > 0.005) "${Ui.money(left)} left" else "Repaid") { onPick(name, left) }
        }
        row(other, "") { onOther() }
        dlg.show()
        Ui.dress(dlg)
    }

    private fun hasAmount(): Boolean {
        val value = amountInput.text.toString().trim().toDoubleOrNull()
        if (value == null || value <= 0.0) {
            Ui.vibrate(this, 90)
            scroll.smoothScrollTo(0, 0)
            amountInput.error = "Enter the amount first"
            amountInput.requestFocus()
            return false
        }
        return true
    }

    private fun save(type: String, category: String, note: String) {
        if (!hasAmount()) return
        val value = amountInput.text.toString().trim().toDouble()
        Ui.vibrate(this, 45)
        // A card can't send money: that goes from GPay (the sheet does the same)
        val from = if (type == "Sent" && payment in cards) "GPay" else payment
        val id = UploadWorker.enqueue(this, value, type, category, from, note)
        Prefs.countUse(this, category)
        added.add(Added(id, value, type, category, note, System.currentTimeMillis()))

        // Ready for the next one; the payment method stays as it was
        amountInput.text.clear()
        amountInput.error = null
        renderAdded()
        amountInput.requestFocus()
        (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(amountInput, 0)
        scroll.smoothScrollTo(0, 0)
    }

    private fun undo() {
        val e = added.removeLastOrNull() ?: return
        Ui.vibrate(this, 30)
        UploadWorker.undo(this, e.id)
        Prefs.countUse(this, e.category, -1, e.ts)
        renderAdded()
    }

    private fun renderAdded() {
        status.text = if (added.isEmpty()) Prefs.name(this) else "${added.size} added"
        status.setTextColor(if (added.isEmpty()) Ui.MUTED else Ui.TEXT)
        closeHolder.removeAllViews()
        closeHolder.addView(
            if (added.isEmpty()) Ui.iconButton(this, R.drawable.ic_close, "Close") { finish() }
            else Ui.link(this, "Done") { finish() }.apply { setPadding(dp(14), 0, dp(4), 0) }
        )
        lastRow.visibility = if (added.isEmpty()) View.GONE else View.VISIBLE
        added.lastOrNull()?.let {
            val what = when {
                it.category.equals(Prefs.BORROW_TAG, ignoreCase = true) && it.note.isNotEmpty() -> "Borrowed from ${it.note},"
                it.category.equals(Prefs.REPAY_TAG, ignoreCase = true) && it.note.isNotEmpty() -> "Repaid ${it.note},"
                it.type == "Sent" -> "Sent to ${Prefs.familyName(this, it.note)},"
                it.note.isNotEmpty() -> it.note
                it.type == "Transfer" -> "${Ui.short(it.category)} bill"
                else -> Ui.short(it.category)
            }
            lastText.text = "$what ${Ui.money(it.amount)} saved"
        }
    }
}
