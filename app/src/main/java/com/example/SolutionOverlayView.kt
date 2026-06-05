package com.example

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.view.View

class SolutionOverlayView(context: Context) : View(context) {
    private var cells: List<CellSolution> = emptyList()
    fun getCells(): List<CellSolution> = cells
    var gridRect: Rect = Rect()
        private set
    
    private var gridPreviewEnabled = false
    private var animationStartTime = 0L

    // Color definitions
    val TEXT_COLORS = listOf(
        Color.WHITE, 
        Color.GREEN, 
        Color.CYAN, 
        Color.YELLOW, 
        Color.parseColor("#FF5722"), // Orange
        Color.parseColor("#E040FB"), // Purple
        Color.parseColor("#FF1744")  // Crimson Red
    )
    var textColorIndex = 0
        private set

    // Keypad calibration configuration
    var numpadEnabled = true
        set(value) {
            field = value
            invalidate()
        }
    var numpadYPercent = 0.85f
        set(value) {
            field = value.coerceIn(0.1f, 0.98f)
            invalidate()
        }
    var numpadWidthPercent = 0.96f
        set(value) {
            field = value.coerceIn(0.3f, 1.0f)
            invalidate()
        }
    var numpadStyle = 0 // 0 = Row 1x9, 1 = Grid 3x3
        set(value) {
            field = value
            invalidate()
        }

    // Interactive Drag Calibration Attributes
    var isEditMode = false
        set(value) {
            field = value
            invalidate()
        }

    var overlayOpacity: Float = 1.0f
        set(value) {
            field = value.coerceIn(0.1f, 1.0f)
            updatePaintsAlpha()
            invalidate()
        }

    interface OnCalibrationChangeListener {
        fun onGridPositionChanged(newRect: Rect)
        fun onKeypadPositionChanged(yPercent: Float, widthPercent: Float)
    }

    var calibrationChangeListener: OnCalibrationChangeListener? = null

    private var isDraggingNumpad = false
    private var isDraggingGrid = false
    private var isResizingGrid = false
    private var lastTouchX = 0f
    private var lastTouchY = 0f

    // Paint for premium monochrome text digits (stark white)
    private val paintWhite = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }

    // Outer thick black stroke outlining the digit so it's readable on ANY background
    private val paintOutline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
        textAlign = Paint.Align.CENTER
        style = Paint.Style.STROKE
        strokeWidth = 6f
    }

    // Calibration grid drawing paints
    private val paintCalibrationGrid = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#7FFFFFFF") // Translucent white
        style = Paint.Style.STROKE
        strokeWidth = 2f
        pathEffect = DashPathEffect(floatArrayOf(10f, 10f), 0f)
    }

    private val paintCalibrationOuter = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 4f
    }

    // Futuristic sci-fi laser scanner paints
    private val paintLaser = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF003C") // Sleek crimson laser
        strokeWidth = 8f
        style = Paint.Style.STROKE
    }

    private val paintLaserGlow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#33FF003C") // Glowing shadow overlay
        strokeWidth = 24f
        style = Paint.Style.STROKE
    }

    // Keypad visualization paints
    private val paintNumpadCircle = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#4400FFCC") // Neon translucent cyan/teal
        style = Paint.Style.FILL
    }
    private val paintNumpadBorder = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF00FFCC") // Neon bright cyan/teal border
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }
    private val paintNumpadText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.create("monospace", Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }

    init {
        setBackgroundColor(Color.TRANSPARENT)
    }

    private fun dpToPx(dp: Int): Int = (dp * resources.displayMetrics.density).toInt()

    fun getTextColorName(): String {
        return when (textColorIndex) {
            0 -> "WHITE"
            1 -> "NEON GREEN"
            2 -> "ELECTRIC CYAN"
            3 -> "AMBER GOLD"
            4 -> "BRIGHT ORANGE"
            5 -> "COOL PURPLE"
            6 -> "BRIGHT RED"
            else -> "WHITE"
        }
    }

    fun setTextColorIndex(index: Int) {
        textColorIndex = index.coerceIn(0, TEXT_COLORS.lastIndex)
        val colorVal = TEXT_COLORS[textColorIndex]
        paintWhite.color = colorVal
        paintNumpadBorder.color = colorVal
        updatePaintsAlpha()
        invalidate()
    }

    private fun updatePaintsAlpha() {
        val alphaInt = (overlayOpacity * 255).toInt()
        paintWhite.alpha = alphaInt
        paintOutline.alpha = (overlayOpacity * 180).toInt()
        paintCalibrationOuter.alpha = alphaInt
        paintCalibrationGrid.alpha = (overlayOpacity * 127).toInt()
        paintLaserGlow.alpha = (overlayOpacity * 51).toInt()
        
        paintNumpadBorder.alpha = alphaInt
        paintNumpadText.alpha = alphaInt
        
        val colorVal = TEXT_COLORS[textColorIndex]
        val alphaColor = (colorVal and 0x00FFFFFF) or (((overlayOpacity * 0.27f) * 255).toInt() shl 24)
        paintNumpadCircle.color = alphaColor
    }

    fun getKeyPosition(digit: Int, width: Int, height: Int): android.graphics.Point {
        val pt = android.graphics.Point()
        if (numpadStyle == 0) {
            // Horizontal row (1 to 9)
            val usableW = width * numpadWidthPercent
            val startX = (width - usableW) / 2f
            val cellW = usableW / 9f
            val x = startX + (digit - 1 + 0.5f) * cellW
            val y = height * numpadYPercent
            pt.set(x.toInt(), y.toInt())
        } else {
            // 3x3 Grid
            // Row is (digit - 1) / 3, Col is (digit - 1) % 3
            val r = (digit - 1) / 3
            val c = (digit - 1) % 3
            val usableW = width * numpadWidthPercent
            val startX = (width - usableW) / 2f
            val cellW = usableW / 3f
            val cellH = (height * 0.12f) / 3f // grid is about 12% of screen height
            val x = startX + (c + 0.5f) * cellW
            val y = (height * numpadYPercent) + (r - 1) * cellH
            pt.set(x.toInt(), y.toInt())
        }
        return pt
    }

    fun setSolution(cells: List<CellSolution>, gridRect: Rect) {
        this.cells = cells
        this.gridRect = Rect(gridRect)
        this.animationStartTime = System.currentTimeMillis()
        invalidate()
    }

    fun setGridRect(newRect: Rect) {
        this.gridRect = Rect(newRect)
        invalidate()
    }

    fun setGridPreviewEnabled(enabled: Boolean) {
        this.gridPreviewEnabled = enabled
        invalidate()
    }

    fun isGridPreviewEnabled(): Boolean = gridPreviewEnabled

    fun clear() {
        cells = emptyList()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val currentTime = System.currentTimeMillis()
        val elapsed = currentTime - animationStartTime

        // Draw calibration grid if enabled (even if cells are empty)
        if (gridPreviewEnabled && !gridRect.isEmpty) {
            drawCalibrationGrid(canvas)
        }

        // Draw virtual numpad dots if enabled (so they can be calibrated even before solving)
        if (numpadEnabled) {
            val w = width
            val h = height
            val r = dpToPx(16).toFloat()
            paintNumpadText.textSize = r * 1.1f
            for (digit in 1..9) {
                val pt = getKeyPosition(digit, w, h)
                canvas.drawCircle(pt.x.toFloat(), pt.y.toFloat(), r, paintNumpadCircle)
                canvas.drawCircle(pt.x.toFloat(), pt.y.toFloat(), r, paintNumpadBorder)
                val fm = paintNumpadText.fontMetrics
                val yOff = -(fm.ascent + fm.descent) / 2f
                canvas.drawText(digit.toString(), pt.x.toFloat(), pt.y.toFloat() + yOff, paintNumpadText)
            }
        }

        if (isEditMode) {
            // Draw instructional overlay text in the center
            val guidePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#FFFFD166") // Pastel yellow/orange
                textSize = dpToPx(13).toFloat()
                typeface = Typeface.create("monospace", Typeface.BOLD)
                textAlign = Paint.Align.CENTER
            }
            canvas.drawText("CALIBRATION MODE: DRAG OVERLAYS TO PLACE THEM", (width / 2).toFloat(), dpToPx(55).toFloat(), guidePaint)
            canvas.drawText("DRAG GRID TO MOVE | DRAG YELLOW CORNER TO RESIZE", (width / 2).toFloat(), dpToPx(72).toFloat(), guidePaint)
            canvas.drawText("DRAG KEYPAD AREA TO ALIGN BUTTON SPOTS", (width / 2).toFloat(), dpToPx(89).toFloat(), guidePaint)

            // Draw orange/yellow resizing corner handle at bottom-right of gridRect
            if (!gridRect.isEmpty) {
                val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.parseColor("#FFFFD166")
                    style = Paint.Style.FILL
                }
                canvas.drawCircle(gridRect.right.toFloat(), gridRect.bottom.toFloat(), dpToPx(12).toFloat(), handlePaint)
                
                handlePaint.apply {
                    color = Color.BLACK
                    style = Paint.Style.STROKE
                    strokeWidth = 3f
                }
                canvas.drawCircle(gridRect.right.toFloat(), gridRect.bottom.toFloat(), dpToPx(12).toFloat(), handlePaint)
            }
        }

        if (cells.isEmpty() || gridRect.isEmpty) return

        val cellW = gridRect.width() / 9f
        val cellH = gridRect.height() / 9f
        val baseFontSize = cellW * 0.55f

        for (cell in cells) {
            val cx = gridRect.left + (cell.col - 1 + 0.5f) * cellW
            val cy = gridRect.top + (cell.row - 1 + 0.5f) * cellH

            // Satisfying grid stagger animation timings
            val delayMs = (cell.row - 1) * 30 + (cell.col - 1) * 20
            val cellElapsed = elapsed - delayMs

            val scale = when {
                cellElapsed < 0 -> 0f
                cellElapsed > 350 -> 1f
                else -> {
                    // Out-back elastic spring bounce easing formula
                    val p = cellElapsed / 350f
                    val t = p - 1f
                    1f + 1.50158f * t * t * t + 0.50158f * t * t
                }
            }

            if (scale > 0f) {
                val fontSize = baseFontSize * scale
                paintWhite.textSize = fontSize
                paintOutline.textSize = fontSize

                // Vertical text centering baseline calculation
                val fm = paintWhite.fontMetrics
                val yOff = -(fm.ascent + fm.descent) / 2f

                val text = cell.digit.toString()

                // Draw high-contrast black outline
                canvas.drawText(text, cx, cy + yOff, paintOutline)
                // Draw crisp white fill digits
                canvas.drawText(text, cx, cy + yOff, paintWhite)
            }
        }

        // Animated red futuristic scanner sweep
        if (elapsed < 1000) {
            val progress = elapsed / 1000f
            val laserY = gridRect.top + progress * gridRect.height()

            canvas.drawLine(gridRect.left.toFloat(), laserY, gridRect.right.toFloat(), laserY, paintLaserGlow)
            canvas.drawLine(gridRect.left.toFloat(), laserY, gridRect.right.toFloat(), laserY, paintLaser)
        }

        // Loop animation draw loops smoothly
        if (elapsed < 1400) {
            postInvalidateOnAnimation()
        }
    }

    private fun drawCalibrationGrid(canvas: Canvas) {
        // Outer border box
        canvas.drawRect(gridRect, paintCalibrationOuter)

        val cellW = gridRect.width() / 9f
        val cellH = gridRect.height() / 9f

        // Draw internal grid lines
        for (i in 1..8) {
            // Vertical lines
            val vx = gridRect.left + i * cellW
            canvas.drawLine(vx, gridRect.top.toFloat(), vx, gridRect.bottom.toFloat(), paintCalibrationGrid)

            // Horizontal lines
            val hy = gridRect.top + i * cellH
            canvas.drawLine(gridRect.left.toFloat(), hy, gridRect.right.toFloat(), hy, paintCalibrationGrid)
        }
        
        // Draw 3x3 block thicker indicator corners
        val blockW = cellW * 3
        val blockH = cellH * 3
        val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#B3FFFFFF")
            style = Paint.Style.STROKE
            strokeWidth = 4f
        }
        for (r in 1..2) {
            val by = gridRect.top + r * blockH
            canvas.drawLine(gridRect.left.toFloat(), by, gridRect.right.toFloat(), by, subPaint)
        }
        for (c in 1..2) {
            val bx = gridRect.left + c * blockW
            canvas.drawLine(bx, gridRect.top.toFloat(), bx, gridRect.bottom.toFloat(), subPaint)
        }
    }

    override fun onTouchEvent(event: android.view.MotionEvent): Boolean {
        if (!isEditMode) return false

        val x = event.x
        val y = event.y

        when (event.action) {
            android.view.MotionEvent.ACTION_DOWN -> {
                lastTouchX = x
                lastTouchY = y

                // 1. Check if touch is near the bottom-right corner of gridRect to resize
                val resizeRadius = dpToPx(32)
                val distanceToCorner = Math.hypot((x - gridRect.right).toDouble(), (y - gridRect.bottom).toDouble())
                if (distanceToCorner < resizeRadius && !gridRect.isEmpty) {
                    isResizingGrid = true
                    isDraggingGrid = false
                    isDraggingNumpad = false
                    return true
                }

                // 2. Check if touch is near the keypad row Y percent
                val kpY = height * numpadYPercent
                val isNearKeypadY = Math.abs(y - kpY) < dpToPx(35)
                if (isNearKeypadY && numpadEnabled) {
                    isDraggingNumpad = true
                    isDraggingGrid = false
                    isResizingGrid = false
                    return true
                }

                // 3. Check if touch is inside the gridRect to drag/move
                if (gridRect.contains(x.toInt(), y.toInt())) {
                    isDraggingGrid = true
                    isResizingGrid = false
                    isDraggingNumpad = false
                    return true
                }
            }
            android.view.MotionEvent.ACTION_MOVE -> {
                val dx = x - lastTouchX
                val dy = y - lastTouchY

                if (isResizingGrid) {
                    val newRight = (gridRect.right + dx).toInt().coerceAtLeast(gridRect.left + dpToPx(100))
                    val newBottom = (gridRect.bottom + dy).toInt().coerceAtLeast(gridRect.top + dpToPx(100))
                    gridRect.right = newRight
                    gridRect.bottom = newBottom
                    invalidate()
                } else if (isDraggingGrid) {
                    gridRect.offset(dx.toInt(), dy.toInt())
                    // Clamp bounds
                    if (gridRect.left < 0) gridRect.offset(-gridRect.left, 0)
                    if (gridRect.top < 0) gridRect.offset(0, -gridRect.top)
                    if (gridRect.right > width) gridRect.offset(width - gridRect.right, 0)
                    if (gridRect.bottom > height) gridRect.offset(0, height - gridRect.bottom)
                    invalidate()
                } else if (isDraggingNumpad) {
                    numpadYPercent = (y / height).coerceIn(0.1f, 0.98f)
                    
                    val dxFromCenter = Math.abs(x - width / 2f)
                    numpadWidthPercent = ((dxFromCenter * 2f) / width).coerceIn(0.3f, 1.0f)
                    invalidate()
                }

                lastTouchX = x
                lastTouchY = y
            }
            android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                if (isDraggingGrid || isResizingGrid) {
                    calibrationChangeListener?.onGridPositionChanged(gridRect)
                } else if (isDraggingNumpad) {
                    calibrationChangeListener?.onKeypadPositionChanged(numpadYPercent, numpadWidthPercent)
                }
                isDraggingGrid = false
                isResizingGrid = false
                isDraggingNumpad = false
            }
        }
        return true
    }
}
