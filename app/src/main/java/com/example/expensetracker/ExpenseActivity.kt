package com.example.expensetracker

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.*

/**
 * Quick-add sheet (opened by a shake, the notification, the tile or Add).
 * Type the amount, tap a tag: it's saved, and the sheet is ready for the next one.
 * Done, Back or a tap outside closes it.
 *
 *  Payment: GPay, Cash, Card (Card reveals the user's cards; the specific card is stored)
 *  Spent on: everyday tags, the ones usual for this time of day first ("Things bought" asks what)
 *  Came in, Put away
 *  Rent, bills, card bills: one row that opens the rarely used tags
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
    private lateinit var noteBox: LinearLayout
    private lateinit var noteInput: EditText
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

        // "Things bought": what was bought, then save
        noteBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(0, dp(8), 0, 0)
        }
        noteInput = Ui.input(this, "What did you buy?", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES)
        noteBox.addView(noteInput, LinearLayout.LayoutParams(0, dp(48), 1f).apply { rightMargin = dp(8) })
        noteBox.addView(Ui.button(this, "Save") {
            save("Expense", Prefs.THINGS_TAG, noteInput.text.toString().trim())
        }.apply { setPadding(dp(20), 0, dp(20), 0) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)))

        val cardSet = cards.toSet()
        sheet.addView(section("Spent on"))
        sheet.addView(tagGrid(Prefs.byUsage(this, Prefs.expenseCategories(this)), "Expense"))
        sheet.addView(noteBox)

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

    /** One-tap tags. [type]: Expense, Income, Savings, Fixed or Transfer (card bill). */
    private fun tagGrid(tags: List<String>, type: String): GridLayout {
        val grid = GridLayout(this).apply { columnCount = 3 }
        val gap = dp(4)
        tags.forEach { tag ->
            val asks = type == "Expense" && tag.equals(Prefs.THINGS_TAG, ignoreCase = true)
            val btn = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                minimumHeight = dp(68)
                setPadding(dp(4), dp(10), dp(4), dp(8))
                background = Ui.pressable(this@ExpenseActivity, Ui.RAISED, 14)
                isClickable = true
                setOnClickListener { if (asks) askWhatWasBought() else save(type, tag, "") }
                addView(Ui.icon(this@ExpenseActivity, if (type == "Transfer") R.drawable.tag_card else Ui.tagIcon(tag), Ui.tagColor(tag), 24))
                addView(Ui.text(this@ExpenseActivity, Ui.short(tag) + if (asks) "…" else "", 14f).apply {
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

    private fun askWhatWasBought() {
        if (!hasAmount()) return
        noteBox.visibility = View.VISIBLE
        noteInput.requestFocus()
        (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(noteInput, 0)
        scroll.post { scroll.smoothScrollTo(0, noteBox.top - dp(80)) }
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
        val id = UploadWorker.enqueue(this, value, type, category, payment, note)
        Prefs.countUse(this, category)
        added.add(Added(id, value, type, category, note, System.currentTimeMillis()))

        // Ready for the next one; the payment method stays as it was
        amountInput.text.clear()
        amountInput.error = null
        noteInput.text.clear()
        noteBox.visibility = View.GONE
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
                it.note.isNotEmpty() -> it.note
                it.type == "Transfer" -> "${Ui.short(it.category)} bill"
                else -> Ui.short(it.category)
            }
            lastText.text = "$what ${Ui.money(it.amount)} saved"
        }
    }
}
