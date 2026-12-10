package com.tapdesk

import android.graphics.Color
import android.graphics.drawable.GradientDrawable

object Renk {
    val ZEMIN = Color.rgb(0x01, 0x01, 0x02)
    val YUZEY = Color.rgb(0x14, 0x15, 0x16)
    val CIZGI = Color.rgb(0x34, 0x34, 0x3a)
    val YAZI = Color.rgb(0xf7, 0xf8, 0xf8)
    val YAZI_SOLUK = Color.rgb(0x8a, 0x8f, 0x98)
    val VURGU = Color.rgb(0x5e, 0x6a, 0xd2)

    /** Yarı saydam tuş zemini (görüntünün üstünde). */
    val TUS = Color.argb(0x99, 0x14, 0x15, 0x16)

    fun kutu(dolgu: Int, cizgi: Int, d: Float, kose: Float = 6f) = GradientDrawable().apply {
        setColor(dolgu)
        setStroke(d.toInt().coerceAtLeast(1), cizgi)
        cornerRadius = kose * d
    }
}
