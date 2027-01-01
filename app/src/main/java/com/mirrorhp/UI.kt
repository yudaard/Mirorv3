package com.mirrorhp

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat

/** Kumpulan helper tampilan supaya seluruh aplikasi punya gaya yang konsisten:
 * kartu bulat gelap, tombol isi untuk aksi utama, tombol garis untuk aksi sekunder,
 * dan status pill dengan titik warna. Dipakai di MainActivity, bukan tampilan bawaan Android. */
object UI {
    fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
    private fun Context.c(id: Int) = ContextCompat.getColor(this, id)

    fun rounded(fill: Int, radiusDp: Int, ctx: Context, strokeColor: Int? = null, strokeDp: Int = 0) =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = ctx.dp(radiusDp).toFloat()
            setColor(fill)
            if (strokeColor != null) setStroke(ctx.dp(strokeDp).coerceAtLeast(1), strokeColor)
        }

    fun Context.primaryButton(text: String, action: () -> Unit) = Button(this).apply {
        this.text = text
        isAllCaps = false
        setTextColor(Color.parseColor("#0B1120"))
        typeface = Typeface.DEFAULT_BOLD
        background = rounded(c(R.color.accent), 14, this@primaryButton)
        setPadding(dp(20), dp(14), dp(20), dp(14))
        stateListAnimator = null
        setOnClickListener { action() }
    }

    fun Context.dangerButton(text: String, action: () -> Unit) = Button(this).apply {
        this.text = text
        isAllCaps = false
        setTextColor(Color.parseColor("#2A1C0E"))
        typeface = Typeface.DEFAULT_BOLD
        background = rounded(c(R.color.warn), 14, this@dangerButton)
        setPadding(dp(20), dp(14), dp(20), dp(14))
        stateListAnimator = null
        setOnClickListener { action() }
    }

    fun Context.ghostButton(text: String, action: () -> Unit) = Button(this).apply {
        this.text = text
        isAllCaps = false
        setTextColor(c(R.color.text_primary))
        background = rounded(Color.TRANSPARENT, 14, this@ghostButton, c(R.color.stroke), 1)
        setPadding(dp(20), dp(14), dp(20), dp(14))
        stateListAnimator = null
        setOnClickListener { action() }
    }

    fun Context.sectionCard(title: String? = null): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(c(R.color.surface), 18, this@sectionCard)
            setPadding(dp(18), dp(18), dp(18), dp(18))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(16) }
        }
        if (title != null) card.addView(TextView(this).apply {
            text = title
            setTextColor(c(R.color.text_primary))
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, dp(12))
        })
        return card
    }

    /** Baris status dengan titik warna: teal = tersambung, kuning = menunggu, abu = diam. */
    fun Context.statusPill(): Triple<LinearLayout, View, TextView> {
        val dot = View(this).apply {
            background = rounded(c(R.color.idle_dot), 6, this@statusPill)
            layoutParams = LinearLayout.LayoutParams(dp(10), dp(10)).apply { marginEnd = dp(10) }
        }
        val label = TextView(this).apply {
            setTextColor(c(R.color.text_primary))
            textSize = 14f
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(c(R.color.surface_alt), 999, this@statusPill)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            addView(dot); addView(label)
        }
        return Triple(row, dot, label)
    }

    fun setDot(dot: View, ctx: Context, colorRes: Int) {
        dot.background = rounded(ContextCompat.getColor(ctx, colorRes), 6, ctx)
    }

    fun spacer(ctx: Context, heightDp: Int) = View(ctx).apply {
        layoutParams = LinearLayout.LayoutParams(-1, ctx.dp(heightDp))
    }
}
