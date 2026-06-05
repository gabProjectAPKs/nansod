package com.example

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class OverlayService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val client = DokuSolverClient()

    private lateinit var wm: WindowManager
    private lateinit var panelView: LinearLayout
    private lateinit var solutionView: SolutionOverlayView
    private lateinit var bubbleView: LinearLayout

    private lateinit var panelParams: WindowManager.LayoutParams
    private lateinit var overlayParams: WindowManager.LayoutParams
    private lateinit var bubbleParams: WindowManager.LayoutParams
    private lateinit var terminalText: TextView
    private lateinit var terminalScrollView: ScrollView

    private var mediaProjection: MediaProjection? = null
    private var persistentImageReader: ImageReader? = null
    private var persistentVirtualDisplay: android.hardware.display.VirtualDisplay? = null
    private var isEditModeEnabled = false
    private val systemLogs = StringBuilder()

    // Premium utility states
    private var isGridLocked = false
    private var isMinimized = false

    // Keypad and visual color states
    private var numpadYPercent = 0.85f
    private var numpadWidthPercent = 0.96f
    private var numpadStyle = 0 // 0 = Row, 1 = 3x3 Grid
    private var numpadEnabled = true
    private var textColorIndex = 0
    private var tapMode = 0 // 0 = Cell-First, 1 = Digit-First
    private var tapSpeedMode = 2 // 0 = FASTEST, 1 = BALANCED, 2 = ROBUST, 3 = SLOW/ANIMATED

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        createNotificationChannel()
        setupOverlayViews()
        
        logToTerminal("INIT: Console activated.")
        logToTerminal("STATUS: Overlays granted.")
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                "nansod_service",
                "NanSod Solver Service",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Foreground Service for NanSod Screen Capture overlay"
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    // Dual-state foreground starter: Starts correctly on API 34+
    private fun startServiceAsForeground(hasMediaProjection: Boolean) {
        val notification = NotificationCompat.Builder(this, "nansod_service")
            .setContentTitle("NanSod HUD Active")
            .setContentText("Sleek overlay solver is running in background")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && hasMediaProjection) {
            try {
                startForeground(
                    1337,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                )
            } catch (e: Exception) {
                // Fallback to standard foreground if any OEM exception occurs
                android.util.Log.e("OverlayService", "Failed to start foreground with projection type", e)
                startForeground(1337, notification)
            }
        } else {
            startForeground(1337, notification)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Android 14+ STRICT constraint: To call getMediaProjection(), the service must ALREADY be
        // running as a foreground service of type FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION.
        // Therefore we start foreground immediately upon receiving start command.
        startServiceAsForeground(true)

        if (intent != null) {
            val resultCode = intent.getIntExtra("resultCode", 0)
            val data = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra("data", Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra<Intent>("data")
            }

            if (resultCode != 0 && data != null) {
                serviceScope.launch {
                    // Small delay to allow Android OS to register this service as running as foreground with FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                    delay(350)
                    try {
                        val mpManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                        mediaProjection = mpManager.getMediaProjection(resultCode, data)
                        logToTerminal("STATUS: Projection obtained.")
                        initCapturePipeline()
                    } catch (e: Exception) {
                        android.util.Log.e("OverlayService", "Error registration of projection token", e)
                        logToTerminal("ERR: Token error: " + e.message)
                    }
                }
            }
        }

        return START_NOT_STICKY
    }

    private fun dpToPx(dp: Int): Int {
        return (dp * resources.displayMetrics.density).toInt()
    }

    private fun getOverlayType(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
    }

    private fun setupOverlayViews() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
            android.util.Log.e("OverlayService", "Draw overlay permission is not granted. Stopping service.")
            stopSelf()
            return
        }

        val overlayType = getOverlayType()

        // Window 1: Draggable monochrome dashboard
        panelParams = WindowManager.LayoutParams(
            dpToPx(240), // Premium balanced width
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dpToPx(16)
            y = dpToPx(120)
        }

        // Window 2: Fullscreen opaque text overlay layout, NO_LIMITS aligned
        overlayParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
        }

        // Minimizable floating action trigger button params
        bubbleParams = WindowManager.LayoutParams(
            dpToPx(56),
            dpToPx(56),
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dpToPx(16)
            y = dpToPx(120)
        }

        // Minimalist retro floating button layout and drag support
        bubbleView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            val bg = GradientDrawable().apply {
                setColor(Color.BLACK)
                setStroke(dpToPx(2), Color.WHITE)
                cornerRadius = dpToPx(4).toFloat()
            }
            background = bg
        }

        val bubbleText = TextView(this).apply {
            text = "HUD"
            setTextColor(Color.WHITE)
            textSize = 12f
            typeface = Typeface.create("monospace", Typeface.BOLD)
            gravity = Gravity.CENTER
        }
        bubbleView.addView(bubbleText)

        var bubbleLastX = 0
        var bubbleLastY = 0
        var bubbleTouchX = 0f
        var bubbleTouchY = 0f
        var didMove = false

        bubbleView.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    bubbleLastX = bubbleParams.x
                    bubbleLastY = bubbleParams.y
                    bubbleTouchX = event.rawX
                    bubbleTouchY = event.rawY
                    didMove = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - bubbleTouchX
                    val dy = event.rawY - bubbleTouchY
                    if (java.lang.Math.abs(dx) > dpToPx(5) || java.lang.Math.abs(dy) > dpToPx(5)) {
                        didMove = true
                    }
                    bubbleParams.x = (bubbleLastX + dx).toInt()
                    bubbleParams.y = (bubbleLastY + dy).toInt()
                    try {
                        wm.updateViewLayout(bubbleView, bubbleParams)
                    } catch (e: Exception) {
                        e.printStackTrace()
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!didMove) {
                        expandPanel()
                    }
                    true
                }
                else -> false
            }
        }

        // Restoring persistent keypad & color options from SharedPreferences
        val prefs = getSharedPreferences("nansod_prefs", Context.MODE_PRIVATE)
        isGridLocked = prefs.getBoolean("is_grid_locked", false)
        numpadYPercent = prefs.getFloat("numpad_y_percent", 0.82f) // let's default to slightly higher than 0.85 if not calibrated (0.82 matches perfectly)
        numpadWidthPercent = prefs.getFloat("numpad_width_percent", 0.96f)
        numpadStyle = prefs.getInt("numpad_style", 0)
        numpadEnabled = prefs.getBoolean("numpad_enabled", true)
        textColorIndex = prefs.getInt("text_color_index", 0)
        tapMode = prefs.getInt("tap_mode", 0)
        tapSpeedMode = prefs.getInt("tap_speed_mode", 2)
        val savedOpacity = prefs.getFloat("overlay_opacity", 1.0f)

        // Create overlay and pre-initialize a centered grid rect
        solutionView = SolutionOverlayView(this).apply {
            numpadYPercent = this@OverlayService.numpadYPercent
            numpadWidthPercent = this@OverlayService.numpadWidthPercent
            numpadStyle = this@OverlayService.numpadStyle
            numpadEnabled = this@OverlayService.numpadEnabled
            overlayOpacity = savedOpacity
            setTextColorIndex(this@OverlayService.textColorIndex)

            calibrationChangeListener = object : SolutionOverlayView.OnCalibrationChangeListener {
                override fun onGridPositionChanged(newRect: Rect) {
                    getSharedPreferences("nansod_prefs", Context.MODE_PRIVATE).edit().apply {
                        putInt("grid_left", newRect.left)
                        putInt("grid_top", newRect.top)
                        putInt("grid_right", newRect.right)
                        putInt("grid_bottom", newRect.bottom)
                        apply()
                    }
                    logToTerminal("CALIBRATE: Saved drag grid bounds.")
                }

                override fun onKeypadPositionChanged(yPercent: Float, widthPercent: Float) {
                    this@OverlayService.numpadYPercent = yPercent
                    this@OverlayService.numpadWidthPercent = widthPercent
                    getSharedPreferences("nansod_prefs", Context.MODE_PRIVATE).edit().apply {
                        putFloat("numpad_y_percent", yPercent)
                        putFloat("numpad_width_percent", widthPercent)
                        apply()
                    }
                    logToTerminal("CALIBRATE: Saved dots Y=${String.format(java.util.Locale.US, "%.2f", yPercent)} W=${String.format(java.util.Locale.US, "%.2f", widthPercent)}")
                }
            }
        }
        
        val dm = resources.displayMetrics
        val savedLeft = prefs.getInt("grid_left", -1)
        val savedTop = prefs.getInt("grid_top", -1)
        val savedRight = prefs.getInt("grid_right", -1)
        val savedBottom = prefs.getInt("grid_bottom", -1)
        
        val activeGridRect = if (savedLeft != -1 && savedTop != -1 && savedRight != -1 && savedBottom != -1) {
            Rect(savedLeft, savedTop, savedRight, savedBottom)
        } else {
            val initGridSize = (dm.widthPixels * 0.92f).toInt()
            val initGx = (dm.widthPixels - initGridSize) / 2
            val initGy = (dm.heightPixels - initGridSize) / 2 - dpToPx(20)
            Rect(initGx, initGy, initGx + initGridSize, initGy + initGridSize)
        }
        solutionView.setSolution(emptyList(), activeGridRect)

        try {
            wm.addView(solutionView, overlayParams)
        } catch (e: Exception) {
            android.util.Log.e("OverlayService", "Error adding solutionView to WindowManager", e)
        }

        // Load persistent HUD opacity from SharedPreferences
        val panelLevelsList = listOf(1.0f, 0.90f, 0.80f, 0.60f, 0.40f)
        var panelIndexInt = panelLevelsList.indexOf(prefs.getFloat("panel_opacity", 1.0f))
        if (panelIndexInt == -1) panelIndexInt = 0
        val initialPanelOp = panelLevelsList[panelIndexInt]

        // REDESIGN: Stark pixelated black-and-white minimalist panel container
        panelView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpToPx(14), dpToPx(14), dpToPx(14), dpToPx(14))
            val bg = GradientDrawable().apply {
                setColor(Color.argb((initialPanelOp * 255).toInt(), 0, 0, 0)) // pure matte black background with transparency
                setStroke(dpToPx(2), Color.WHITE)      // thick white outline frame
                cornerRadius = dpToPx(2).toFloat()     // retro square corners
            }
            background = bg
        }

        // Sleek layout title dragging bar
        val titleLayout = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dpToPx(6))
        }
        val titleText = TextView(this).apply {
            text = "NANSOD HUD"
            setTextColor(Color.WHITE)
            textSize = 14f
            typeface = Typeface.create("monospace", Typeface.BOLD)
        }
        val dragIndicator = TextView(this).apply {
            text = " [DRAG]"
            setTextColor(Color.parseColor("#80FFFFFF"))
            textSize = 10f
            typeface = Typeface.MONOSPACE
        }
        titleLayout.addView(titleText)
        titleLayout.addView(dragIndicator)
        panelView.addView(titleLayout)

        // Title row touch handler for drag movement
        var lastX = 0f
        var lastY = 0f
        titleLayout.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    lastX = event.rawX
                    lastY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val deltaX = event.rawX - lastX
                    val deltaY = event.rawY - lastY
                    panelParams.x += deltaX.toInt()
                    panelParams.y += deltaY.toInt()

                    try {
                        wm.updateViewLayout(panelView, panelParams)
                    } catch (e: Exception) {
                        e.printStackTrace()
                    }

                    lastX = event.rawX
                    lastY = event.rawY
                    true
                }
                else -> false
            }
        }

        // Developed by Gab MONOSPACE CREDIT FRAME
        val creditsLayout = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dpToPx(8))
        }
        val creditsText = TextView(this).apply {
            text = "DEV: GAB | SYSTEM: READY"
            setTextColor(Color.parseColor("#B3FFFFFF"))
            textSize = 10f
            typeface = Typeface.MONOSPACE
        }
        creditsLayout.addView(creditsText)
        panelView.addView(creditsLayout)

        // Solid thin divider line
        val divider = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dpToPx(1))
            setBackgroundColor(Color.WHITE)
        }
        panelView.addView(divider)

        // Button Layout Options (Full width layout params)
        val btnParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = dpToPx(6)
        }

        // Initialize logging terminal views early so they are ready for the solver tab
        terminalScrollView = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dpToPx(100) // generous debugging terminal window height
            ).apply {
                topMargin = dpToPx(6)
            }
            setBackgroundColor(Color.BLACK)
            setPadding(dpToPx(6), dpToPx(6), dpToPx(6), dpToPx(6))
        }
        terminalText = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 10f
            typeface = Typeface.MONOSPACE
        }
        terminalScrollView.addView(terminalText)

        // TAB BAR BUTTON ROW
        val tabRowLayout = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dpToPx(4)
                bottomMargin = dpToPx(4)
            }
        }

        // Create the three sub containers for our tabs
        val tabSolverContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val tabCalibContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val tabSettingsContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        val btnTabs = mutableListOf<Button>()
        val tabNames = listOf("SOLVE", "CALIB", "SETUP")

        fun selectTab(index: Int) {
            tabSolverContent.visibility = if (index == 0) View.VISIBLE else View.GONE
            tabCalibContent.visibility = if (index == 1) View.VISIBLE else View.GONE
            tabSettingsContent.visibility = if (index == 2) View.VISIBLE else View.GONE

            for (i in btnTabs.indices) {
                val btn = btnTabs[i]
                if (i == index) {
                    btn.setTextColor(Color.BLACK)
                    btn.background = GradientDrawable().apply {
                        setColor(Color.WHITE)
                        cornerRadius = dpToPx(2).toFloat()
                    }
                } else {
                    btn.setTextColor(Color.WHITE)
                    btn.background = GradientDrawable().apply {
                        setColor(Color.BLACK)
                        setStroke(dpToPx(1), Color.WHITE)
                        cornerRadius = dpToPx(2).toFloat()
                    }
                }
            }
        }

        for (i in tabNames.indices) {
            val tabName = tabNames[i]
            val btn = Button(this).apply {
                text = tabName
                textSize = 10f
                typeface = Typeface.create("monospace", Typeface.BOLD)
                setPadding(0, dpToPx(2), 0, dpToPx(2))
                layoutParams = LinearLayout.LayoutParams(0, dpToPx(28), 1f).apply {
                    if (i > 0) leftMargin = dpToPx(4)
                }
            }
            btn.setOnClickListener { selectTab(i) }
            btnTabs.add(btn)
            tabRowLayout.addView(btn)
        }
        panelView.addView(tabRowLayout)

        // Divider under the Tab bar
        val subDivider = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dpToPx(1))
            setBackgroundColor(Color.WHITE)
        }
        panelView.addView(subDivider)

        val contentScrollView = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dpToPx(360) // comfort scroll depth
            ).apply {
                topMargin = dpToPx(4)
            }
            isVerticalScrollBarEnabled = true
        }

        val contentLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        contentScrollView.addView(contentLayout)
        panelView.addView(contentScrollView)

        // Pack tab containers inside the main content wrapper
        contentLayout.addView(tabSolverContent)
        contentLayout.addView(tabCalibContent)
        contentLayout.addView(tabSettingsContent)

        // ============================================
        // POPULATE TAB 1: SOLVER
        // ============================================
        // 1. CAPTURE & SOLVE core action
        val btnCapture = createPremiumMonoButton("CAPTURE & SOLVE", true) {
            onCaptureClick()
        }
        tabSolverContent.addView(btnCapture, btnParams)

        // 2. AUTO-TAP CELLS
        val btnAutoTap = createPremiumMonoButton("AUTO-TAP CELLS", true) {
            autoTapSolvedCells()
        }
        tabSolverContent.addView(btnAutoTap, btnParams)

        // 13. WIPE SOLUTIONS LAYER
        val btnClear = createPremiumMonoButton("CLEAR SCAN DATA", false) {
            solutionView.clear()
            logToTerminal("SOLVER: Data wiped.")
        }
        tabSolverContent.addView(btnClear, btnParams)

        // 14. COMPRESSION CONSOLE HEADER & BODY
        val consoleHeader = TextView(this).apply {
            text = "TERMINAL DIAGNOS"
            setTextColor(Color.WHITE)
            textSize = 11f
            typeface = Typeface.create("monospace", Typeface.BOLD)
            setPadding(0, dpToPx(10), 0, dpToPx(2))
        }
        tabSolverContent.addView(consoleHeader)
        tabSolverContent.addView(terminalScrollView)


        // ============================================
        // POPULATE TAB 2: CALIBRATE
        // ============================================
        // 2b. TOUCH CALIBRATION EDIT TOGGLE (Drag grid / dots)
        var btnEditOverlays: Button? = null
        btnEditOverlays = createPremiumMonoButton(if (isEditModeEnabled) "EDIT OVERLAYS: ACTIVE" else "EDIT OVERLAYS: OFF", false) {
            isEditModeEnabled = !isEditModeEnabled
            solutionView.isEditMode = isEditModeEnabled
            setOverlayTouchable(isEditModeEnabled)
            btnEditOverlays?.text = if (isEditModeEnabled) "EDIT OVERLAYS: ACTIVE" else "EDIT OVERLAYS: OFF"
            logToTerminal("CALIBRATE: Touch edit mode " + if (isEditModeEnabled) "ENABLED" else "DISABLED")
        }
        tabCalibContent.addView(btnEditOverlays, btnParams)

        // 5. LOCK GRID ALIGNMENT
        var btnGridLock: Button? = null
        btnGridLock = createPremiumMonoButton(if (isGridLocked) "GRID LOCK: LOCKED" else "GRID LOCK: UNLOCKED", false) {
            isGridLocked = !isGridLocked
            btnGridLock?.text = if (isGridLocked) "GRID LOCK: LOCKED" else "GRID LOCK: UNLOCKED"
            logToTerminal("LOCK: Grid alignment " + if (isGridLocked) "LOCKED" else "EDITABLE")
        }
        tabCalibContent.addView(btnGridLock, btnParams)

        // 6. TOGGLE VISUAL OVERLAY GRID
        var btnGridToggle: Button? = null
        btnGridToggle = createPremiumMonoButton(if (solutionView.isGridPreviewEnabled()) "GRID VIEW: ON" else "GRID VIEW: OFF", false) {
            val nextState = !solutionView.isGridPreviewEnabled()
            solutionView.setGridPreviewEnabled(nextState)
            btnGridToggle?.text = if (nextState) "GRID VIEW: ON" else "GRID VIEW: OFF"
            logToTerminal("CALIBRATION: Grid " + if (nextState) "Shown" else "Hidden")
        }
        tabCalibContent.addView(btnGridToggle, btnParams)

        // 7. KEYPAD INPUT INDICATORS VISIBILITY
        var btnKpToggle: Button? = null
        btnKpToggle = createPremiumMonoButton(if (numpadEnabled) "KEYPAD DOTS: ON" else "KEYPAD DOTS: OFF", false) {
            numpadEnabled = !numpadEnabled
            solutionView.numpadEnabled = numpadEnabled
            getSharedPreferences("nansod_prefs", Context.MODE_PRIVATE).edit().putBoolean("numpad_enabled", numpadEnabled).apply()
            btnKpToggle?.text = if (numpadEnabled) "KEYPAD DOTS: ON" else "KEYPAD DOTS: OFF"
            logToTerminal("KEYPAD: Markers " + if (numpadEnabled) "enabled" else "disabled")
        }
        tabCalibContent.addView(btnKpToggle, btnParams)

        // 8. KEYPAD GRID SELECTOR STYLES (1x9 ROW vs 3x3 GRID)
        var btnKpStyle: Button? = null
        btnKpStyle = createPremiumMonoButton(if (numpadStyle == 0) "LAYOUT: 1x9 ROW" else "LAYOUT: 3x3 GRID", false) {
            numpadStyle = (numpadStyle + 1) % 2
            solutionView.numpadStyle = numpadStyle
            getSharedPreferences("nansod_prefs", Context.MODE_PRIVATE).edit().putInt("numpad_style", numpadStyle).apply()
            btnKpStyle?.text = if (numpadStyle == 0) "LAYOUT: 1x9 ROW" else "LAYOUT: 3x3 GRID"
            logToTerminal("KEYPAD: Switched to " + if (numpadStyle == 0) "1x9 ROW" else "3x3 GRID")
        }
        tabCalibContent.addView(btnKpStyle, btnParams)

        // 9. RE-ALIGNMENT CANVAS BOUNDS PANEL CONTROLS
        val calibrationHeader = TextView(this).apply {
            text = "FRAME REALIGN / OFFSET"
            setTextColor(Color.WHITE)
            textSize = 11f
            typeface = Typeface.create("monospace", Typeface.BOLD)
            setPadding(0, dpToPx(8), 0, dpToPx(2))
        }
        tabCalibContent.addView(calibrationHeader)

        val nudgeControlRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dpToPx(4))
        }

        val btnNudgeLeft = createSmallNudgeButton("<") { nudgeGrid(-25, 0, 0) }
        val btnNudgeUp = createSmallNudgeButton("^") { nudgeGrid(0, -25, 0) }
        val btnNudgeDown = createSmallNudgeButton("v") { nudgeGrid(0, 25, 0) }
        val btnNudgeRight = createSmallNudgeButton(">") { nudgeGrid(25, 0, 0) }
        val btnScaleShrink = createSmallNudgeButton("-") { nudgeGrid(0, 0, -32) }
        val btnScaleGrow = createSmallNudgeButton("+") { nudgeGrid(0, 0, 32) }

        nudgeControlRow.addView(btnNudgeLeft)
        nudgeControlRow.addView(btnNudgeUp)
        nudgeControlRow.addView(btnNudgeDown)
        nudgeControlRow.addView(btnNudgeRight)
        nudgeControlRow.addView(btnScaleShrink)
        nudgeControlRow.addView(btnScaleGrow)
        tabCalibContent.addView(nudgeControlRow)

        // 10. RE-ALIGNMENT KEYPAD DOTS POSITION CONTROLS
        val keypadHeader = TextView(this).apply {
            text = "KEYPAD CALIBRATION"
            setTextColor(Color.WHITE)
            textSize = 11f
            typeface = Typeface.create("monospace", Typeface.BOLD)
            setPadding(0, dpToPx(8), 0, dpToPx(2))
        }
        tabCalibContent.addView(keypadHeader)

        val keypadControlRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dpToPx(4))
        }

        val btnKpWidthShrink = createSmallNudgeButton("<") { nudgeKeypad(0f, -0.02f) }
        val btnKpUp = createSmallNudgeButton("^") { nudgeKeypad(-0.01f, 0f) }
        val btnKpDown = createSmallNudgeButton("v") { nudgeKeypad(0.01f, 0f) }
        val btnKpWidthGrow = createSmallNudgeButton(">") { nudgeKeypad(0f, 0.02f) }

        keypadControlRow.addView(btnKpWidthShrink)
        keypadControlRow.addView(btnKpUp)
        keypadControlRow.addView(btnKpDown)
        keypadControlRow.addView(btnKpWidthGrow)
        tabCalibContent.addView(keypadControlRow)

        // 11. SCANNER RESET UTILITY
        val btnResetCalibration = createPremiumMonoButton("RESET SCANNER RECT", false) {
            if (isGridLocked) {
                logToTerminal("WARN: Grid is LOCKED.")
                return@createPremiumMonoButton
            }
            val initGridSize2 = (dm.widthPixels * 0.92f).toInt()
            val initGx2 = (dm.widthPixels - initGridSize2) / 2
            val initGy2 = (dm.heightPixels - initGridSize2) / 2 - dpToPx(20)
            solutionView.setSolution(emptyList(), Rect(initGx2, initGy2, initGx2 + initGridSize2, initGy2 + initGridSize2))
            logToTerminal("SCANNER: Rect re-centered.")
        }
        tabCalibContent.addView(btnResetCalibration, btnParams)

        // 12. KEYPAD RESET COORDINATES UTILITY
        val btnResetKeypad = createPremiumMonoButton("RESET KEYPAD POS", false) {
            numpadYPercent = 0.82f
            numpadWidthPercent = 0.96f
            solutionView.numpadYPercent = numpadYPercent
            solutionView.numpadWidthPercent = numpadWidthPercent
            getSharedPreferences("nansod_prefs", Context.MODE_PRIVATE).edit().apply {
                putFloat("numpad_y_percent", numpadYPercent)
                putFloat("numpad_width_percent", numpadWidthPercent)
                apply()
            }
            logToTerminal("KEYPAD: Coordinates reset.")
        }
        tabCalibContent.addView(btnResetKeypad, btnParams)


        // ============================================
        // POPULATE TAB 3: SETTINGS / ABOUT
        // ============================================
        // 3. INPUT MODE STYLE TOGGLE
        var btnTapMode: Button? = null
        btnTapMode = createPremiumMonoButton(if (tapMode == 0) "TAP STYLE: CELL-FIRST" else "TAP STYLE: DIGIT-FIRST", false) {
            tapMode = (tapMode + 1) % 2
            getSharedPreferences("nansod_prefs", Context.MODE_PRIVATE).edit().putInt("tap_mode", tapMode).apply()
            btnTapMode?.text = if (tapMode == 0) "TAP STYLE: CELL-FIRST" else "TAP STYLE: DIGIT-FIRST"
            logToTerminal("TAP: Style set to " + if (tapMode == 0) "CELL-FIRST" else "DIGIT-FIRST")
        }
        tabSettingsContent.addView(btnTapMode, btnParams)

        // 17. TAP TIMING SPEED CYCLER
        var btnTapSpeed: Button? = null
        val speedLabels = listOf("FASTEST (120ms)", "BALANCED (250ms)", "ROBUST (380ms)", "SLOW (600ms)")
        btnTapSpeed = createPremiumMonoButton("TAP SPEED: " + speedLabels[tapSpeedMode], false) {
            tapSpeedMode = (tapSpeedMode + 1) % 4
            getSharedPreferences("nansod_prefs", Context.MODE_PRIVATE).edit().putInt("tap_speed_mode", tapSpeedMode).apply()
            btnTapSpeed?.text = "TAP SPEED: " + speedLabels[tapSpeedMode]
            logToTerminal("TAP: Speed set to " + speedLabels[tapSpeedMode])
        }
        tabSettingsContent.addView(btnTapSpeed, btnParams)

        // 4. COLOR ACCENTS CYCLER
        var btnColorToggle: Button? = null
        btnColorToggle = createPremiumMonoButton("COLOR: " + solutionView.getTextColorName(), false) {
            textColorIndex = (textColorIndex + 1) % 7
            solutionView.setTextColorIndex(textColorIndex)
            btnColorToggle?.text = "COLOR: " + solutionView.getTextColorName()
            getSharedPreferences("nansod_prefs", Context.MODE_PRIVATE).edit().putInt("text_color_index", textColorIndex).apply()
            logToTerminal("COLOR: Switched to " + solutionView.getTextColorName())
        }
        tabSettingsContent.addView(btnColorToggle, btnParams)

        // 2c. OVERLAY OPACITY TOGGLE
        var btnOpacityToggle: Button? = null
        val opacityLevels = listOf(1.0f, 0.75f, 0.50f, 0.30f, 0.15f)
        val opacityLabels = listOf("100%", "75%", "50%", "30%", "15%")
        var opacityIndex = opacityLevels.indexOf(prefs.getFloat("overlay_opacity", 1.0f))
        if (opacityIndex == -1) opacityIndex = 0
        btnOpacityToggle = createPremiumMonoButton("OVERLAY OPACITY: " + opacityLabels[opacityIndex], false) {
            opacityIndex = (opacityIndex + 1) % opacityLevels.size
            val selectedOp = opacityLevels[opacityIndex]
            solutionView.overlayOpacity = selectedOp
            btnOpacityToggle?.text = "OVERLAY OPACITY: " + opacityLabels[opacityIndex]
            getSharedPreferences("nansod_prefs", Context.MODE_PRIVATE).edit().putFloat("overlay_opacity", selectedOp).apply()
            logToTerminal("OPACITY: Set overlay alpha to " + opacityLabels[opacityIndex])
        }
        tabSettingsContent.addView(btnOpacityToggle, btnParams)

        // 2d. HUD OPACITY TOGGLE
        var btnPanelOpacity: Button? = null
        val panelLevels = listOf(1.0f, 0.90f, 0.80f, 0.60f, 0.40f)
        val panelLabels = listOf("100%", "90%", "80%", "60%", "40%")
        var panelIndex = panelLevels.indexOf(prefs.getFloat("panel_opacity", 1.0f))
        if (panelIndex == -1) panelIndex = 0
        btnPanelOpacity = createPremiumMonoButton("HUD OPACITY: " + panelLabels[panelIndex], false) {
            panelIndex = (panelIndex + 1) % panelLevels.size
            val selectedPanelOp = panelLevels[panelIndex]
            
            val bgOp = GradientDrawable().apply {
                setColor(Color.argb((selectedPanelOp * 255).toInt(), 0, 0, 0))
                setStroke(dpToPx(2), Color.WHITE)
                cornerRadius = dpToPx(2).toFloat()
            }
            panelView.background = bgOp
            
            btnPanelOpacity?.text = "HUD OPACITY: " + panelLabels[panelIndex]
            getSharedPreferences("nansod_prefs", Context.MODE_PRIVATE).edit().putFloat("panel_opacity", selectedPanelOp).apply()
            logToTerminal("OPACITY: Set HUD alpha to " + panelLabels[panelIndex])
        }
        tabSettingsContent.addView(btnPanelOpacity, btnParams)

        // 15. MINIMIZE HUD
        val btnMinimize = createPremiumMonoButton("MINIMIZE HUD", false) {
            minimizePanel()
        }
        tabSettingsContent.addView(btnMinimize, btnParams)

        // 16. SHUTDOWN OVERLAY SERVICE
        val btnClose = createPremiumMonoButton("SHUTDOWN", false) {
            stopSelf()
        }
        tabSettingsContent.addView(btnClose, btnParams)

        // pixelated credits frame/About Box
        val aboutLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpToPx(8), dpToPx(8), dpToPx(8), dpToPx(8))
            val bg = GradientDrawable().apply {
                setColor(Color.argb(30, 255, 255, 255))
                setStroke(dpToPx(1), Color.WHITE)
                cornerRadius = dpToPx(1).toFloat()
            }
            background = bg
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dpToPx(10)
            }
        }
        val aboutTitle = TextView(this).apply {
            text = "NANSOD SOLVER premium"
            setTextColor(Color.WHITE)
            textSize = 10f
            typeface = Typeface.create("monospace", Typeface.BOLD)
            gravity = Gravity.CENTER
        }
        val aboutText = TextView(this).apply {
            text = "Ver: 2.5a (Stable)\nAI: Gemini Flash 1.5/2.0\nTap Automation: Active\nAcc. Service: Integrated\n\nDeveloped with precision by GAB"
            setTextColor(Color.parseColor("#B3FFFFFF"))
            textSize = 9.5f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
        }
        aboutLayout.addView(aboutTitle)
        aboutLayout.addView(aboutText)
        tabSettingsContent.addView(aboutLayout)

        // Initialize display to Solver Tab
        selectTab(0)

        try {
            wm.addView(panelView, panelParams)
        } catch (e: Exception) {
            android.util.Log.e("OverlayService", "Error adding panelView to WindowManager", e)
        }
    }

    private fun createPremiumMonoButton(
        label: String,
        isFilledStyle: Boolean,
        onClick: () -> Unit
    ): Button {
        return Button(this).apply {
            text = label
            isAllCaps = true
            textSize = 11f
            typeface = Typeface.create("monospace", Typeface.BOLD)
            setPadding(dpToPx(10), dpToPx(6), dpToPx(10), dpToPx(6))
            
            if (isFilledStyle) {
                // High contrast stark solid white block button
                setTextColor(Color.BLACK)
                val bgFill = GradientDrawable().apply {
                    setColor(Color.WHITE)
                    setStroke(dpToPx(1), Color.WHITE)
                    cornerRadius = dpToPx(2).toFloat() // stark retro edge
                }
                background = bgFill
            } else {
                // Sleek retro outlined button style
                setTextColor(Color.WHITE)
                val bgOutline = GradientDrawable().apply {
                    setColor(Color.BLACK)
                    setStroke(dpToPx(1), Color.WHITE)
                    cornerRadius = dpToPx(2).toFloat() // stark retro edge
                }
                background = bgOutline
            }

            setOnClickListener { onClick() }
        }
    }

    private fun createSmallNudgeButton(label: String, onClick: () -> Unit): Button {
        val size = dpToPx(32)
        return Button(this).apply {
            text = label
            setTextColor(Color.WHITE)
            textSize = 12f
            typeface = Typeface.create("monospace", Typeface.BOLD)
            setPadding(0, 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(size, size).apply {
                rightMargin = dpToPx(4)
            }
            val bg = GradientDrawable().apply {
                setColor(Color.BLACK)
                setStroke(dpToPx(1), Color.WHITE)
                cornerRadius = dpToPx(2).toFloat()
            }
            background = bg
            setOnClickListener { onClick() }
        }
    }

    private fun minimizePanel() {
        if (!isMinimized) {
            isMinimized = true
            try {
                wm.removeView(panelView)
            } catch (e: Exception) {
                e.printStackTrace()
            }
            // Sync bubble coordinates with the panel's current position
            bubbleParams.x = panelParams.x
            bubbleParams.y = panelParams.y

            try {
                wm.addView(bubbleView, bubbleParams)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    private fun nudgeKeypad(dy: Float, dWidth: Float) {
        numpadYPercent = (numpadYPercent + dy).coerceIn(0.1f, 0.98f)
        numpadWidthPercent = (numpadWidthPercent + dWidth).coerceIn(0.3f, 1.0f)
        
        solutionView.numpadYPercent = numpadYPercent
        solutionView.numpadWidthPercent = numpadWidthPercent
        
        getSharedPreferences("nansod_prefs", Context.MODE_PRIVATE).edit().apply {
            putFloat("numpad_y_percent", numpadYPercent)
            putFloat("numpad_width_percent", numpadWidthPercent)
            apply()
        }
        logToTerminal("KEYPAD: YPercent=${String.format(java.util.Locale.US, "%.2f", numpadYPercent)} WPercent=${String.format(java.util.Locale.US, "%.2f", numpadWidthPercent)}")
    }

    private fun autoTapSolvedCells() {
        val activeSvc = MyAccessibilityService.activeInstance
        if (activeSvc == null) {
            logToTerminal("WARN: Enable Accessibility.")
            return
        }
        val currentCells = solutionView.getCells()
        val rect = solutionView.gridRect
        if (currentCells.isEmpty() || rect.isEmpty) {
            logToTerminal("WARN: Solved data empty.")
            return
        }

        serviceScope.launch {
            logToTerminal("TAP: Auto-tapping empty cells...")
            // Hide panel briefly during tapping so it doesn't block tap coordinates
            withContext(Dispatchers.Main) {
                try {
                    wm.removeView(panelView)
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
            delay(200)

            val selectDelay = when (tapSpeedMode) {
                0 -> 120L
                1 -> 250L
                2 -> 380L
                3 -> 600L
                else -> 380L
            }
            val inputDelay = when (tapSpeedMode) {
                0 -> 180L
                1 -> 300L
                2 -> 450L
                3 -> 800L
                else -> 450L
            }

            val cellW = rect.width() / 9f
            val cellH = rect.height() / 9f

            val dm = resources.displayMetrics
            val sw = dm.widthPixels
            val sh = dm.heightPixels

            if (tapMode == 0) {
                // Cell-First Mode: Click cell center, then click numpad key, then repeat
                for (cell in currentCells) {
                    val cx = rect.left + (cell.col - 1 + 0.5f) * cellW
                    val cy = rect.top + (cell.row - 1 + 0.5f) * cellH

                    // 1. Click on the cell center
                    activeSvc.simulateClick(cx, cy)
                    delay(selectDelay) // Custom delay for game cell selection animation

                    // 2. Click on corresponding number key on the game's numpad using calibrated coordinates
                    val kp = solutionView.getKeyPosition(cell.digit, sw, sh)
                    activeSvc.simulateClick(kp.x.toFloat(), kp.y.toFloat())
                    delay(inputDelay) // Spacing buffer to let the input complete perfectly
                }
            } else {
                // Digit-First Mode: Click numpad key for digit, then click all cells for that digit
                val grouped = currentCells.groupBy { it.digit }
                for (digit in 1..9) {
                    val cellsForDigit = grouped[digit] ?: continue
                    
                    // 1. Click the digit key first using calibrated coordinates
                    val kp = solutionView.getKeyPosition(digit, sw, sh)
                    activeSvc.simulateClick(kp.x.toFloat(), kp.y.toFloat())
                    delay(inputDelay)

                    // 2. Click all cells having this digit
                    for (cell in cellsForDigit) {
                        val cx = rect.left + (cell.col - 1 + 0.5f) * cellW
                        val cy = rect.top + (cell.row - 1 + 0.5f) * cellH
                        
                        activeSvc.simulateClick(cx, cy)
                        delay(selectDelay)
                    }
                    delay(selectDelay)
                }
            }

            withContext(Dispatchers.Main) {
                try {
                    wm.addView(panelView, panelParams)
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
            logToTerminal("TAP: Completed sequence.")
        }
    }

    private fun expandPanel() {
        if (isMinimized) {
            isMinimized = false
            try {
                wm.removeView(bubbleView)
            } catch (e: Exception) {
                e.printStackTrace()
            }
            // Sync panel back to bubble's drag position
            panelParams.x = bubbleParams.x
            panelParams.y = bubbleParams.y
            try {
                wm.addView(panelView, panelParams)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    private fun logToTerminal(message: String) {
        if (!::terminalText.isInitialized) return
        terminalText.post {
            systemLogs.append("> ").append(message).append("\n")
            terminalText.text = systemLogs.toString()
            // Scroll live updates down to bottom automatically
            terminalScrollView.post {
                terminalScrollView.fullScroll(ScrollView.FOCUS_DOWN)
            }
        }
    }

    private fun nudgeGrid(dx: Int, dy: Int, dSize: Int) {
        if (isGridLocked) {
            logToTerminal("WARN: Bounds are LOCKED.")
            return
        }
        val rect = solutionView.gridRect
        if (rect.isEmpty) return
        
        // Compute manual offset updates
        val newLeft = rect.left + dx - (dSize / 2)
        val newRight = rect.right + dx + (dSize / 2)
        val newTop = rect.top + dy - (dSize / 2)
        val newBottom = rect.bottom + dy + (dSize / 2)

        val updatedRect = Rect(newLeft, newTop, newRight, newBottom)
        solutionView.setGridRect(updatedRect)
        logToTerminal("ALIGN: xy=${updatedRect.left},${updatedRect.top} sz=${updatedRect.width()}")
        
        // Save manual offsets as well to persist
        getSharedPreferences("nansod_prefs", Context.MODE_PRIVATE).edit().apply {
            putInt("grid_left", updatedRect.left)
            putInt("grid_top", updatedRect.top)
            putInt("grid_right", updatedRect.right)
            putInt("grid_bottom", updatedRect.bottom)
            apply()
        }
    }

    private fun setOverlayTouchable(touchable: Boolean) {
        if (touchable) {
            overlayParams.flags = overlayParams.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        } else {
            overlayParams.flags = overlayParams.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        try {
            wm.updateViewLayout(solutionView, overlayParams)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun onCaptureClick() {
        serviceScope.launch {
            logToTerminal("HUD: Hiding dashboard...")

            // 1. Hide panel and solution overlay, wait for them to disappear from the screenshot
            withContext(Dispatchers.Main) {
                try {
                    solutionView.visibility = View.INVISIBLE
                } catch (e: Exception) {
                    e.printStackTrace()
                }
                try {
                    wm.removeView(panelView)
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
            delay(400)

            // 2. Capture screen called with extremely robust handler
            logToTerminal("HUD: Launching snapshot...")
            val bitmap = captureScreen()

            // 3. Restore panel view and solution overlay
            withContext(Dispatchers.Main) {
                try {
                    solutionView.visibility = View.VISIBLE
                } catch (e: Exception) {
                    e.printStackTrace()
                }
                try {
                    wm.addView(panelView, panelParams)
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }

            if (bitmap == null) {
                logToTerminal("ERR: Screenshot acquisition null.")
                return@launch
            }

            // 4. Send to DokuSolver AI
            logToTerminal("HTTP: Sending grid matrices...")
            val currentGridRect = if (solutionView.gridRect.isEmpty) {
                GridDetector.detect(bitmap)
            } else {
                solutionView.gridRect
            }

            val prefs = getSharedPreferences("nansod_prefs", Context.MODE_PRIVATE)
            val savedKey = prefs.getString("gemini_api_key", null)

            val solution = try {
                client.solve(bitmap, currentGridRect, savedKey) { msg -> 
                    // Remove unicode emojis completely
                    val sanitizedMsg = msg
                        .replace("📤", "UPLOAD")
                        .replace("📷", "CAPTURE")
                        .replace("🧠", "SOLVER")
                        .replace("📋", "RESOLVER")
                        .replace("✅", "SUCCESS")
                        .replace("❌", "FAILURE")
                    logToTerminal("AI: " + sanitizedMsg) 
                }
            } catch (e: Exception) {
                logToTerminal("AI ERR: " + e.message)
                bitmap.recycle()
                return@launch
            }

            // 5. Detect grid bounds in the screenshot
            logToTerminal("CV: Scanning boundaries...")
            val geminiBounds = client.lastDetectedBounds
            val gridRect = if (isGridLocked) {
                currentGridRect
            } else if (geminiBounds != null && geminiBounds.width() > 0 && geminiBounds.height() > 0) {
                val dm = resources.displayMetrics
                val w = dm.widthPixels
                val h = dm.heightPixels
                val left = (geminiBounds.left / 1000f * w).toInt()
                val top = (geminiBounds.top / 1000f * h).toInt()
                val right = (geminiBounds.right / 1000f * w).toInt()
                val bottom = (geminiBounds.bottom / 1000f * h).toInt()
                android.graphics.Rect(left, top, right, bottom)
            } else {
                currentGridRect
            }
            logToTerminal("CV: Bound L=${gridRect.left} T=${gridRect.top} W=${gridRect.width()}")

            // 6. Compute overlay cells
            val cells = mutableListOf<CellSolution>()
            for (r in 0..8) {
                for (c in 0..8) {
                    if (solution.originalGrid[r][c] == 0) {
                        cells += CellSolution(r + 1, c + 1, solution.solvedGrid[r][c])
                    }
                }
            }

            // 7. Update visual layout view draw layers
            withContext(Dispatchers.Main) {
                solutionView.setSolution(cells, gridRect)
                logToTerminal("SUCCESS: Solved " + cells.size + " values.")
            }

            bitmap.recycle()
        }
    }

    private fun initCapturePipeline() {
        logToTerminal("STATUS: Capture pipeline ready.")
    }

    private suspend fun captureScreen(): Bitmap? = withContext(Dispatchers.IO) {
        val dm = resources.displayMetrics
        val proj = mediaProjection ?: return@withContext null
        
        // Always create a fresh capture pipeline to ensure robust frames are generated on demand
        val imageReader = ImageReader.newInstance(dm.widthPixels, dm.heightPixels, PixelFormat.RGBA_8888, 2)
        val callback = object : MediaProjection.Callback() {}
        
        withContext(Dispatchers.Main) {
            proj.registerCallback(callback, android.os.Handler(android.os.Looper.getMainLooper()))
        }

        var vDisplay: VirtualDisplay? = null
        try {
            vDisplay = proj.createVirtualDisplay(
                "NanSodCapture", dm.widthPixels, dm.heightPixels, dm.densityDpi,
                android.hardware.display.DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader.surface, null, null
            )
            
            // Allow buffer to populate completely
            delay(350)

            var image: android.media.Image? = null
            // Retry loops for acquisition
            for (i in 0..15) {
                try {
                    image = imageReader.acquireLatestImage()
                    if (image != null) break
                } catch (e: Exception) {
                    // Ignore and retry
                }
                delay(60)
            }
            if (image == null) {
                for (i in 0..5) {
                    try {
                        image = imageReader.acquireNextImage()
                        if (image != null) break
                    } catch (e: Exception) {
                        // Ignore
                    }
                    delay(60)
                }
            }

            if (image == null) {
                android.util.Log.e("OverlayService", "Failed to acquire image: Image is null")
                return@withContext null
            }

            try {
                val plane = image.planes[0]
                val buffer = plane.buffer
                val pStride = plane.pixelStride
                val rStride = plane.rowStride
                val padding = rStride - pStride * dm.widthPixels
                val bmpW = dm.widthPixels + padding / pStride

                val bmp = Bitmap.createBitmap(bmpW, dm.heightPixels, Bitmap.Config.ARGB_8888)
                bmp.copyPixelsFromBuffer(buffer)
                
                val resultBmp = if (bmpW != dm.widthPixels) {
                    Bitmap.createBitmap(bmp, 0, 0, dm.widthPixels, dm.heightPixels).also { bmp.recycle() }
                } else {
                    bmp
                }
                resultBmp
            } finally {
                image.close()
            }
        } catch (e: Exception) {
            android.util.Log.e("OverlayService", "Error capturing screen frame", e)
            null
        } finally {
            withContext(Dispatchers.Main) {
                try {
                    proj.unregisterCallback(callback)
                } catch (e: Exception) {
                    // Ignore
                }
            }
            try {
                vDisplay?.release()
            } catch (e: Exception) {
                // Ignore
            }
            try {
                imageReader.close()
            } catch (e: Exception) {
                // Ignore
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        serviceScope.cancel()

        try {
            if (::panelView.isInitialized && !isMinimized) {
                wm.removeView(panelView)
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }

        try {
            if (::bubbleView.isInitialized && isMinimized) {
                wm.removeView(bubbleView)
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }

        try {
            if (::solutionView.isInitialized) wm.removeView(solutionView)
        } catch (e: Exception) {
            e.printStackTrace()
        }

        persistentVirtualDisplay?.release()
        persistentVirtualDisplay = null
        persistentImageReader?.close()
        persistentImageReader = null

        mediaProjection?.stop()
        mediaProjection = null
    }
}
