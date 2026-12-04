package com.dispatch.app

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * The Dispatch design system — one place for the whole look, shared by every
 * screen: deep slate background, calm rounded cards, one strong red for
 * emergency / talk actions, green for primary / available, amber for busy,
 * blue for information. Big comfortable targets (≥48dp) everywhere.
 * Pure framework views + GradientDrawable shapes — no extra dependencies.
 */
object Ui {
    // ---- palette ----
    val BG = Color.rgb(11, 21, 32)          // deep slate, near-black
    val SURFACE = Color.rgb(22, 40, 58)     // card
    val SURFACE2 = Color.rgb(16, 31, 46)    // inset / nav bar
    val STROKE = Color.rgb(43, 66, 88)      // card border
    val TEXT = Color.rgb(233, 242, 246)     // primary text
    val MUTED = Color.rgb(148, 175, 189)    // secondary text
    val FAINT = Color.rgb(104, 130, 148)    // tertiary text
    val RED = Color.rgb(229, 72, 77)        // emergency / talk
    val RED_DARK = Color.rgb(176, 42, 47)
    val GREEN = Color.rgb(0, 168, 132)      // primary / available
    val GREEN_DARK = Color.rgb(6, 122, 96)
    val AMBER = Color.rgb(224, 156, 44)     // busy / waiting
    val BLUE = Color.rgb(74, 163, 223)      // information / en route
    val VIOLET = Color.rgb(146, 120, 224)   // accepted
    val GREY = Color.rgb(96, 116, 132)      // off duty / closed

    fun dp(ctx: Context, v: Int): Int = (v * ctx.resources.displayMetrics.density).toInt()

    // ---- shapes ----
    fun rounded(ctx: Context, fill: Int, radiusDp: Int = 14, stroke: Int = 0): GradientDrawable {
        val g = GradientDrawable()
        g.shape = GradientDrawable.RECTANGLE
        g.setColor(fill)
        g.cornerRadius = dp(ctx, radiusDp).toFloat()
        if (stroke != 0) g.setStroke(dp(ctx, 1), stroke)
        return g
    }
    fun circle(fill: Int): GradientDrawable {
        val g = GradientDrawable()
        g.shape = GradientDrawable.OVAL
        g.setColor(fill)
        return g
    }

    // ---- text ----
    fun text(ctx: Context, s: String, sizeSp: Float = 15f, color: Int = TEXT, bold: Boolean = false): TextView {
        val t = TextView(ctx)
        t.text = s
        t.textSize = sizeSp
        t.setTextColor(color)
        if (bold) t.setTypeface(null, Typeface.BOLD)
        t.setLineSpacing(0f, 1.12f)
        return t
    }
    fun title(ctx: Context, s: String): TextView = text(ctx, s, 22f, TEXT, true)
    fun section(ctx: Context, s: String): TextView {
        val t = text(ctx, s, 16f, TEXT, true)
        t.setPadding(0, dp(ctx, 14), 0, dp(ctx, 6))
        return t
    }
    fun muted(ctx: Context, s: String, sizeSp: Float = 13f): TextView = text(ctx, s, sizeSp, MUTED)

    // ---- layout helpers ----
    fun col(ctx: Context): LinearLayout {
        val l = LinearLayout(ctx)
        l.orientation = LinearLayout.VERTICAL
        return l
    }
    fun row(ctx: Context): LinearLayout {
        val l = LinearLayout(ctx)
        l.orientation = LinearLayout.HORIZONTAL
        l.gravity = Gravity.CENTER_VERTICAL
        return l
    }
    fun lp(w: Int, h: Int, mL: Int = 0, mT: Int = 0, mR: Int = 0, mB: Int = 0, weight: Float = 0f): LinearLayout.LayoutParams {
        val p = if (weight > 0f) LinearLayout.LayoutParams(0, h, weight) else LinearLayout.LayoutParams(w, h)
        p.setMargins(mL, mT, mR, mB)
        return p
    }
    fun matchWrap(mT: Int = 0, mB: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { setMargins(0, mT, 0, mB) }
    fun spacer(ctx: Context, hDp: Int): View {
        val v = View(ctx)
        v.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(ctx, hDp))
        return v
    }

    /** A calm rounded card with consistent padding; add children to it. */
    fun card(ctx: Context): LinearLayout {
        val c = col(ctx)
        c.background = rounded(ctx, SURFACE, 14, STROKE)
        c.setPadding(dp(ctx, 14), dp(ctx, 12), dp(ctx, 14), dp(ctx, 12))
        c.layoutParams = matchWrap(0, dp(ctx, 10))
        return c
    }

    // ---- controls ----
    /** Primary action button (green by default; pass RED for talk/emergency). */
    fun button(ctx: Context, label: String, bg: Int = GREEN, onClick: () -> Unit): Button {
        val b = Button(ctx)
        b.text = label
        b.textSize = 15f
        b.setTypeface(null, Typeface.BOLD)
        b.setTextColor(Color.WHITE)
        b.isAllCaps = false
        b.background = rounded(ctx, bg, 12)
        b.minHeight = dp(ctx, 52)
        b.setPadding(dp(ctx, 16), 0, dp(ctx, 16), 0)
        b.layoutParams = matchWrap(dp(ctx, 5), dp(ctx, 5))
        b.setOnClickListener { onClick() }
        return b
    }
    /** Quiet secondary button (dark surface). */
    fun ghostButton(ctx: Context, label: String, onClick: () -> Unit): Button {
        val b = button(ctx, label, SURFACE) { onClick() }
        b.background = rounded(ctx, SURFACE, 12, STROKE)
        b.setTextColor(TEXT)
        return b
    }
    /** Small inline action button for inside cards (keeps ≥48dp height). */
    fun smallButton(ctx: Context, label: String, bg: Int, onClick: () -> Unit): Button {
        val b = Button(ctx)
        b.text = label
        b.textSize = 13.5f
        b.setTypeface(null, Typeface.BOLD)
        b.setTextColor(Color.WHITE)
        b.isAllCaps = false
        b.background = rounded(ctx, bg, 10)
        b.minHeight = dp(ctx, 48)
        b.setPadding(dp(ctx, 12), 0, dp(ctx, 12), 0)
        b.setOnClickListener { onClick() }
        return b
    }

    /** Dark rounded text field with a label above it. */
    fun field(ctx: Context, label: String, hint: String, inputType: Int = InputType.TYPE_CLASS_TEXT): EditText {
        val e = EditText(ctx)
        e.hint = hint
        e.inputType = inputType
        e.textSize = 16f
        e.setTextColor(TEXT)
        e.setHintTextColor(FAINT)
        e.background = rounded(ctx, SURFACE2, 10, STROKE)
        e.setPadding(dp(ctx, 12), dp(ctx, 12), dp(ctx, 12), dp(ctx, 12))
        e.minHeight = dp(ctx, 52)
        e.layoutParams = matchWrap(0, dp(ctx, 10))
        e.tag = label
        return e
    }
    fun labelledField(ctx: Context, parent: LinearLayout, label: String, hint: String, inputType: Int = InputType.TYPE_CLASS_TEXT): EditText {
        val lab = text(ctx, label, 13f, MUTED, true)
        lab.setPadding(0, dp(ctx, 6), 0, dp(ctx, 4))
        parent.addView(lab)
        val e = field(ctx, label, hint, inputType)
        parent.addView(e)
        return e
    }

    /** Small coloured pill (status chip, tags). */
    fun chip(ctx: Context, label: String, bg: Int, fg: Int = Color.WHITE): TextView {
        val t = text(ctx, label, 11.5f, fg, true)
        t.background = rounded(ctx, bg, 20)
        t.setPadding(dp(ctx, 9), dp(ctx, 4), dp(ctx, 9), dp(ctx, 4))
        return t
    }

    /** Coloured status dot (12dp). */
    fun dot(ctx: Context, color: Int, sizeDp: Int = 12): View {
        val v = View(ctx)
        v.background = circle(color)
        v.layoutParams = LinearLayout.LayoutParams(dp(ctx, sizeDp), dp(ctx, sizeDp))
        return v
    }

    /** Bundled vector icon, tinted. */
    fun icon(ctx: Context, res: Int, color: Int, sizeDp: Int = 24): ImageView {
        val iv = ImageView(ctx)
        iv.setImageResource(res)
        iv.setColorFilter(color)
        iv.layoutParams = ViewGroup.LayoutParams(dp(ctx, sizeDp), dp(ctx, sizeDp))
        return iv
    }

    /** One segment of a segmented control; recolour with [paintSegment]. */
    fun segment(ctx: Context, label: String, onClick: () -> Unit): Button {
        val b = Button(ctx)
        b.text = label
        b.textSize = 14f
        b.setTypeface(null, Typeface.BOLD)
        b.isAllCaps = false
        b.minHeight = dp(ctx, 52)
        b.setPadding(dp(ctx, 6), 0, dp(ctx, 6), 0)
        b.setOnClickListener { onClick() }
        return b
    }
    fun paintSegment(ctx: Context, b: Button, selected: Boolean, color: Int) {
        b.background = rounded(ctx, if (selected) color else SURFACE2, 10, if (selected) color else STROKE)
        b.setTextColor(if (selected) Color.WHITE else MUTED)
    }

    // ---- domain colours ----
    fun statusColor(status: String): Int = when (status) {
        "available" -> GREEN
        "busy" -> AMBER
        "en_route" -> BLUE
        "on_scene" -> AMBER
        "off_duty" -> GREY
        "new" -> AMBER
        "assigned" -> BLUE
        "accepted" -> VIOLET
        "done" -> GREEN
        "cancelled" -> GREY
        else -> MUTED
    }
    fun statusLabel(status: String): String = when (status) {
        "available" -> "Available"
        "busy" -> "Busy"
        "en_route" -> "En route"
        "on_scene" -> "On scene"
        "off_duty" -> "Off duty"
        "new" -> "New"
        "assigned" -> "Assigned"
        "accepted" -> "Accepted"
        "done" -> "Done"
        "cancelled" -> "Cancelled"
        else -> status.replace("_", " ")
    }
}
