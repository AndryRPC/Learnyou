package com.k2fsa.sherpa.onnx

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable

object UiTema {
    const val BG = "#0B1120"
    const val SURFACE = "#111827"
    const val SURFACE_ALT = "#1E293B"
    const val BORDER = "#334155"
    const val TEXT = "#F8FAFC"
    const val TEXT_MUTED = "#94A3B8"
    const val ACCENT = "#22D3EE"
    const val OK = "#059669"
    const val WARN = "#B45309"
    const val DANGER = "#DC2626"

    fun dp(ctx: Context, valor: Int): Int = (valor * ctx.resources.displayMetrics.density).toInt()

    fun fondo(ctx: Context, colorHex: String, radioDp: Float, bordeHex: String? = null): GradientDrawable {
        val d = ctx.resources.displayMetrics.density
        return GradientDrawable().apply {
            setColor(Color.parseColor(colorHex))
            cornerRadius = radioDp * d
            if (bordeHex != null) setStroke((1 * d).toInt().coerceAtLeast(1), Color.parseColor(bordeHex))
        }
    }
}
