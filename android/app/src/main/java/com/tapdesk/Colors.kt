package com.tapdesk

import android.graphics.Color
import android.graphics.drawable.GradientDrawable

object Colors {
    val BACKGROUND = Color.rgb(0x01, 0x01, 0x02)
    val SURFACE = Color.rgb(0x14, 0x15, 0x16)
    val LINE = Color.rgb(0x34, 0x34, 0x3a)
    val TEXT = Color.rgb(0xf7, 0xf8, 0xf8)
    val TEXT_DIM = Color.rgb(0x8a, 0x8f, 0x98)
    val ACCENT = Color.rgb(0x5e, 0x6a, 0xd2)

    /** Semi-transparent key background (drawn over the video). */
    val KEY_BG = Color.argb(0x99, 0x14, 0x15, 0x16)

    fun box(fill: Int, line: Int, d: Float, corner: Float = 6f) = GradientDrawable().apply {
        setColor(fill)
        setStroke(d.toInt().coerceAtLeast(1), line)
        cornerRadius = corner * d
    }
}
