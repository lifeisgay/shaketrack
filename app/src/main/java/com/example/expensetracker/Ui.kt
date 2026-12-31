package com.example.expensetracker

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale
import kotlin.math.abs

/**
 * ShakeTrack's look: charcoal, with colour spent on the money. Each tag has one colour, taken
 * from Indian banknotes, and keeps it on every screen. Saffron marks the action to take.
 */
object Ui {
    // Keep in sync with res/values/colors.xml
    val BG = 0xFF141517.toInt()
    val SURFACE = 0xFF1E2023.toInt()
    val RAISED = 0xFF2A2D31.toInt()
    val LINE = 0xFF2F3337.toInt()
    val LINE_STRONG = 0xFF44494F.toInt()
    val TEXT = 0xFFF4F3EF.toInt()
    val SOFT = 0xFFD0D1CF.toInt()
    val MUTED = 0xFFA0A3A6.toInt()
    val FAINT = 0xFF7C8085.toInt()
    /** The action to take, and what's selected. */
    val ACCENT = 0xFFF6B73C.toInt()
    /** Money that came in. */
    val GREEN = 0xFF84D3A2.toInt()
    /** Close to a limit, or waiting to upload. */
    val AMBER = 0xFFF6B73C.toInt()
    /** Overspent, over a limit, or destructive. */
    val RED = 0xFFF58A7A.toInt()

    // Banknotes, tuned to sit on charcoal: ₹10, ₹20, ₹50, ₹100, ₹200, ₹500, ₹2000 and the old ₹5
    private val NOTE_10 = 0xFFD09672.toInt()
    private val NOTE_20 = 0xFFCDD166.toInt()
    private val NOTE_50 = 0xFF5FBFDD.toInt()
    private val NOTE_100 = 0xFFB3A5EA.toInt()
    private val NOTE_200 = 0xFFF29A4A.toInt()
    val NOTE_500 = 0xFFAEB4AC.toInt()
    private val NOTE_2000 = 0xFFE77FB0.toInt()
    private val NOTE_5 = 0xFF6CC79A.toInt()
    val GOLD = 0xFFF3CE5E.toInt()

    const val RADIUS = 10
    const val PANEL_RADIUS = 18

    // IBM Plex Sans: every digit has the same width, so amounts line up
    var REGULAR: Typeface = Typeface.DEFAULT; private set
    var MEDIUM: Typeface = Typeface.DEFAULT; private set
    var BOLD: Typeface = Typeface.DEFAULT_BOLD; private set
    private var fontsLoaded = false

    /** Call before building a screen. */
    fun loadFonts(c: Context) {
        if (fontsLoaded) return
        fontsLoaded = true
        try {
            REGULAR = c.resources.getFont(R.font.plex_regular)
            MEDIUM = c.resources.getFont(R.font.plex_medium)
            BOLD = c.resources.getFont(R.font.plex_semibold)
        } catch (_: Exception) {} // system font
    }

    /** Puts the app's font on a dialog's own title, message and buttons. Call after show(). */
    fun dress(d: android.app.Dialog) {
        fun walk(v: View) {
            if (v is Button) v.typeface = MEDIUM
            else if (v is TextView && v.typeface != MEDIUM && v.typeface != BOLD) v.typeface = REGULAR
            if (v is ViewGroup) for (k in 0 until v.childCount) walk(v.getChildAt(k))
        }
        d.window?.decorView?.let { walk(it) }
        val title = d.context.resources.getIdentifier("alertTitle", "id", "android")
        d.findViewById<TextView>(title)?.typeface = BOLD
    }

    fun dp(c: Context, v: Int): Int = (v * c.resources.displayMetrics.density).toInt()

    fun round(c: Context, color: Int, radiusDp: Int, stroke: Int = 0) = GradientDrawable().apply {
        cornerRadius = dp(c, radiusDp).toFloat()
        setColor(color)
        if (stroke != 0) setStroke(dp(c, 1), stroke)
    }

    /** Rounded background that ripples when tapped. */
    fun pressable(c: Context, color: Int, radiusDp: Int, stroke: Int = 0, ripple: Int = 0x33FFFFFF) =
        RippleDrawable(ColorStateList.valueOf(ripple), round(c, color, radiusDp, stroke), round(c, 0xFF000000.toInt(), radiusDp))

    fun text(c: Context, t: CharSequence, sizeSp: Float, color: Int = TEXT, bold: Boolean = false) = TextView(c).apply {
        text = t
        textSize = sizeSp
        setTextColor(color)
        typeface = if (bold) MEDIUM else REGULAR
        includeFontPadding = true
    }

    /** Heading above a panel. */
    fun heading(c: Context, t: String) = text(c, t, 15f, SOFT, bold = true).apply {
        setPadding(dp(c, 4), dp(c, 24), 0, dp(c, 10))
    }

    /** Grouped rows on a raised surface. */
    fun panel(c: Context, color: Int = SURFACE, padDp: Int = 16) = LinearLayout(c).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(c, padDp), dp(c, 6), dp(c, padDp), dp(c, 6))
        background = round(c, color, PANEL_RADIUS)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    /** Dark icon on the tag's own colour, the same wherever that tag appears. */
    fun tile(c: Context, res: Int, color: Int = NOTE_500, sizeDp: Int = 40) = FrameLayout(c).apply {
        background = round(c, color, 11)
        addView(icon(c, res, BG, 21), FrameLayout.LayoutParams(dp(c, 21), dp(c, 21), Gravity.CENTER))
        layoutParams = LinearLayout.LayoutParams(dp(c, sizeDp), dp(c, sizeDp)).apply { rightMargin = dp(c, 14) }
    }

    /** A tag's colour. Tags with the same icon share it; unknown tags get a steady one from their name. */
    fun tagColor(tag: String): Int = when (tagIcon(tag)) {
        R.drawable.tag_food -> NOTE_200
        R.drawable.tag_rent -> NOTE_100
        R.drawable.tag_fuel, R.drawable.tag_medicine -> NOTE_2000
        R.drawable.tag_transport, R.drawable.tag_phone -> NOTE_50
        R.drawable.tag_tea, R.drawable.tag_gas -> NOTE_10
        R.drawable.tag_bag, R.drawable.tag_power -> NOTE_20
        R.drawable.tag_person -> NOTE_5
        R.drawable.tag_salary, R.drawable.tag_borrow -> GREEN
        R.drawable.tag_gold -> GOLD
        R.drawable.tag_trend -> NOTE_5
        R.drawable.tag_bank -> NOTE_50
        R.drawable.tag_other -> byName(tag)
        else -> NOTE_500
    }

    fun byName(name: String): Int =
        listOf(NOTE_50, NOTE_2000, NOTE_20, NOTE_100, NOTE_5, NOTE_200)[Math.floorMod(name.hashCode(), 6)]

    /** Icon for a tag, by name; words are matched so tags the family adds get one too. */
    fun tagIcon(tag: String): Int {
        val t = tag.lowercase()
        fun has(vararg w: String) = w.any { t.contains(it) }
        return when {
            has("card", "pay later") -> R.drawable.tag_card
            has("tea", "snack", "coffee") -> R.drawable.tag_tea
            has("food", "restaurant", "grocer", "lunch", "dinner") -> R.drawable.tag_food
            has("fuel", "petrol", "diesel") -> R.drawable.tag_fuel
            has("transport", "travel", "bus", "auto", "cab", "train") -> R.drawable.tag_transport
            has("bought", "shopping", "cloth") -> R.drawable.tag_bag
            has("misc") -> R.drawable.tag_misc
            has("salary") && has("maid") || has("maid", "cook", "helper") -> R.drawable.tag_person
            has("salary", "bonus") || t == "income" -> R.drawable.tag_salary
            has("borrow") -> R.drawable.tag_borrow
            has("repaid", "loan", "emi") -> R.drawable.tag_repay
            has("passive", "mutual", "invest", "stock", "sip") -> R.drawable.tag_trend
            has("gold") -> R.drawable.tag_gold
            has("bank", "savings", "deposit") -> R.drawable.tag_bank
            has("rent", "house") -> R.drawable.tag_rent
            has("electric", "power") -> R.drawable.tag_power
            has("gas") -> R.drawable.tag_gas
            has("medic", "doctor", "health", "hospital") -> R.drawable.tag_medicine
            has("recharge", "mobile", "phone", "internet", "wifi") -> R.drawable.tag_phone
            else -> R.drawable.tag_other
        }
    }

    /** Hairline between rows. */
    fun hairline(c: Context) = View(c).apply {
        setBackgroundColor(LINE)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxOf(1, dp(c, 1) / 2))
    }

    /** Money text with tabular (aligned) digits. */
    fun amount(c: Context, t: CharSequence, sizeSp: Float, color: Int = TEXT) = text(c, t, sizeSp, color).apply {
        fontFeatureSettings = "tnum"
        maxLines = 1
    }

    /** A tinted vector icon. */
    fun icon(c: Context, res: Int, color: Int, sizeDp: Int = 24) = ImageView(c).apply {
        setImageResource(res)
        imageTintList = ColorStateList.valueOf(color)
        layoutParams = LinearLayout.LayoutParams(dp(c, sizeDp), dp(c, sizeDp))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /** Icon with a 48dp touch target. */
    fun iconButton(c: Context, res: Int, description: String, color: Int = SOFT, onClick: () -> Unit) =
        FrameLayout(c).apply {
            background = pressable(c, 0, 24)
            contentDescription = description
            isClickable = true
            setOnClickListener { onClick() }
            addView(icon(c, res, color, 22), FrameLayout.LayoutParams(dp(c, 22), dp(c, 22), Gravity.CENTER))
            layoutParams = LinearLayout.LayoutParams(dp(c, 48), dp(c, 48))
        }

    /** Tappable word, used for toggles and small actions. */
    fun link(c: Context, t: String, color: Int = ACCENT, onClick: () -> Unit) = text(c, t, 15f, color).apply {
        typeface = MEDIUM
        gravity = Gravity.CENTER_VERTICAL
        minHeight = dp(c, 48)
        isClickable = true
        background = pressable(c, 0, RADIUS)
        setOnClickListener { onClick() }
    }

    fun input(c: Context, hint: String, type: Int, sizeSp: Float = 16f) = EditText(c).apply {
        this.hint = hint
        setHintTextColor(FAINT)
        setTextColor(TEXT)
        textSize = sizeSp
        inputType = type
        setSingleLine()
        setPadding(dp(c, 14), dp(c, 12), dp(c, 14), dp(c, 12))
        background = round(c, RAISED, 12, LINE_STRONG)
    }

    fun button(c: Context, t: String, primary: Boolean = true, onClick: () -> Unit) = Button(c).apply {
        text = t
        isAllCaps = false
        textSize = 16f
        typeface = MEDIUM
        minHeight = dp(c, 48)
        stateListAnimator = null
        setTextColor(if (primary) BG else TEXT)
        background = if (primary) pressable(c, ACCENT, 14, ripple = 0x33000000) else pressable(c, RAISED, 14)
        setOnClickListener { onClick() }
    }

    /** Option that can be selected; the selected one is inverted. */
    fun chip(c: Context, t: String, selected: Boolean, onClick: () -> Unit) = TextView(c).apply {
        text = t
        textSize = 15f
        gravity = Gravity.CENTER
        maxLines = 2
        minHeight = dp(c, 48)
        setPadding(dp(c, 12), dp(c, 8), dp(c, 12), dp(c, 8))
        typeface = if (selected) MEDIUM else REGULAR
        setTextColor(if (selected) BG else TEXT)
        background = if (selected) pressable(c, TEXT, 12, ripple = 0x33000000) else pressable(c, RAISED, 12)
        isSelected = selected
        isClickable = true
        setOnClickListener { onClick() }
    }

    /**
     * Shorter wording for the default tags. Display only: the sheet, the server and the
     * special tags all use the full name. Tags the family adds are shown as written.
     */
    fun short(tag: String): String = when (tag) {
        "Tea & snacks" -> "Tea"
        "Miscellaneous" -> "Misc"
        "Things bought" -> "Shopping"
        "Passive income" -> "Passive"
        "Mutual funds / Investments" -> "Funds"
        "Bank / Cash savings" -> "Bank"
        "Rent – Bangalore" -> "Rent, Bangalore"
        "Rent – Home (native)" -> "Rent V&B"
        "Electricity (EB) bill" -> "Electricity"
        "ICICI card" -> "ICICI"
        "Jupiter card" -> "Jupiter"
        "Amazon Pay Later" -> "Pay Later"
        else -> tag
    }

    fun space(c: Context, hDp: Int) = View(c).apply { layoutParams = LinearLayout.LayoutParams(1, dp(c, hDp)) }

    fun money(v: Double, sign: Boolean = false): String {
        val f = android.icu.text.NumberFormat.getNumberInstance(Locale("en", "IN")).apply {
            maximumFractionDigits = if (v % 1.0 == 0.0) 0 else 2
            minimumFractionDigits = maximumFractionDigits
        }
        val prefix = when {
            v < 0 -> "−"
            sign -> "+"
            else -> ""
        }
        return prefix + "₹" + f.format(abs(v))
    }

    fun vibrate(c: Context, ms: Long) {
        try {
            val effect = VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE)
            if (Build.VERSION.SDK_INT >= 31) {
                (c.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator.vibrate(effect)
            } else {
                @Suppress("DEPRECATION")
                (c.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator).vibrate(effect)
            }
        } catch (_: Exception) {}
    }
}
