package com.bymesut1.idm

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.View

/**
 * IDM'deki gibi parça durum çubuğu: gri = bekliyor, mavi = iniyor, yeşil = bitti.
 * bounds verilirse şerit tam o sayıda bölüme ayrılır (ör. 8 bağlantı = 8 bölüm);
 * her bölüm kendi içinde soldan sağa dolar.
 */
class PartsBar(ctx: Context) : View(ctx) {
    var parts: ByteArray? = null
    var bounds: IntArray? = null
    var allDone = false
    private val p = Paint()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), (8 * resources.displayMetrics.density).toInt())
    }

    override fun onDraw(c: Canvas) {
        val gray = Color.parseColor("#DDDDDD")
        val green = Color.parseColor("#1B5E20")
        val blue = Color.parseColor("#1976D2")
        val h = height.toFloat()
        val a = parts
        val b = bounds
        if (a != null && a.isNotEmpty() && b != null && b.size > 1) {
            val n = b.size - 1
            val dm = resources.displayMetrics.density
            val gap = 3f * dm
            val sw = (width - gap * (n - 1)) / n
            for (k in 0 until n) {
                val x0 = k * (sw + gap)
                p.color = gray
                c.drawRect(x0, 0f, x0 + sw, h, p)
                val from = b[k].coerceIn(0, a.size)
                val to = b[k + 1].coerceIn(from, a.size)
                val len = maxOf(1, to - from)
                var dn = 0
                var ac = 0
                for (i in from until to) {
                    val v = a[i].toInt()
                    if (v == 2) dn++ else if (v == 1) ac++
                }
                if (allDone) {
                    dn = len
                    ac = 0
                }
                val gw = sw * dn / len
                if (gw > 0f) {
                    p.color = green
                    c.drawRect(x0, 0f, x0 + gw, h, p)
                }
                if (ac > 0) {
                    val bw = maxOf(sw * ac / len, 3f * dm)
                    p.color = blue
                    c.drawRect(x0 + gw, 0f, minOf(x0 + sw, x0 + gw + bw), h, p)
                }
            }
            return
        }
        p.color = gray
        c.drawRect(0f, 0f, width.toFloat(), h, p)
        if (a == null || a.isEmpty()) return
        val cw = width.toFloat() / a.size
        for (i in a.indices) {
            val s = a[i].toInt()
            if (s == 0 && !allDone) continue
            p.color = if (s == 2 || allDone) green else blue
            c.drawRect(i * cw, 0f, (i + 1) * cw - 0.5f, h, p)
        }
    }
}
