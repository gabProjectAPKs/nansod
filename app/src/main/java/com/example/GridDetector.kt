package com.example

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect

object GridDetector {
    fun detect(bitmap: Bitmap): Rect {
        val w = bitmap.width
        val h = bitmap.height

        // Scan rows for horizontal dark lines (grid borders)
        // "Dark line" = ≥65% of pixels in the center 80% of width are dark (sum RGB < 180)
        val centerX1 = (w * 0.10).toInt()
        val centerX2 = (w * 0.90).toInt()
        val centerSpan = centerX2 - centerX1

        fun rowDarkness(y: Int): Float {
            var dark = 0
            for (x in centerX1 until centerX2 step 3) {
                val p = bitmap.getPixel(x, y)
                if (Color.red(p) + Color.green(p) + Color.blue(p) < 180) dark++
            }
            return dark.toFloat() / (centerSpan / 3)
        }

        // Find top border: first dark row scanning from y=15% down
        var topY = (h * 0.18).toInt()
        for (y in (h * 0.15).toInt() until (h * 0.55).toInt()) {
            if (rowDarkness(y) > 0.55f) { topY = y; break }
        }

        // Find bottom border: first dark row scanning from 85% up
        var bottomY = (h * 0.85).toInt()
        for (y in (h * 0.85).toInt() downTo (h * 0.45).toInt()) {
            if (rowDarkness(y) > 0.55f) { bottomY = y; break }
        }

        // Similarly for left/right using column darkness
        fun colDarkness(x: Int): Float {
            val y1 = topY + (bottomY - topY) / 5
            val y2 = bottomY - (bottomY - topY) / 5
            var dark = 0; var total = 0
            for (y in y1 until y2 step 3) {
                if (y >= h) continue
                val p = bitmap.getPixel(x, y)
                if (Color.red(p) + Color.green(p) + Color.blue(p) < 180) dark++
                total++
            }
            return if (total > 0) dark.toFloat() / total else 0f
        }

        var leftX = (w * 0.02).toInt()
        for (x in (w * 0.01).toInt() until (w * 0.30).toInt()) {
            if (colDarkness(x) > 0.45f) { leftX = x; break }
        }

        var rightX = (w * 0.98).toInt()
        for (x in (w * 0.99).toInt() downTo (w * 0.70).toInt()) {
            if (colDarkness(x) > 0.45f) { rightX = x; break }
        }

        // Sanity-check: grid should be roughly square
        val detectedW = rightX - leftX
        val detectedH = bottomY - topY
        val ratio = detectedW.toFloat() / detectedH.toFloat()
        if (ratio < 0.7f || ratio > 1.3f || detectedW < 100) {
            // Detection failed – fall back to geometric estimate
            val gridSize = (w * 0.94).toInt()
            val gx = (w - gridSize) / 2
            val gy = (h * 0.22).toInt()
            return Rect(gx, gy, gx + gridSize, gy + gridSize)
        }

        return Rect(leftX, topY, rightX, bottomY)
    }
}
