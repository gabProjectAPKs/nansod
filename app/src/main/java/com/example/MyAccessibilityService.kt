package com.example

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.view.accessibility.AccessibilityEvent

class MyAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        android.util.Log.d("MyAccessibilityService", "Accessibility service connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Not used, but required to be declared
    }

    override fun onInterrupt() {
        instance = null
    }

    override fun onDestroy() {
        super.onDestroy()
        instance = null
    }

    fun simulateClick(x: Float, y: Float) {
        val clickPath = Path().apply {
            moveTo(x, y)
            lineTo(x, y) // Ensure the path is non-empty so the stroke is dispatched successfully on all OS vendors
        }
        val gestureBuilder = GestureDescription.Builder()
        val stroke = GestureDescription.StrokeDescription(clickPath, 0, 100) // 100ms stable press duration
        gestureBuilder.addStroke(stroke)
        try {
            dispatchGesture(gestureBuilder.build(), object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    super.onCompleted(gestureDescription)
                    android.util.Log.d("MyAccessibilityService", "Gesture completed successfully at ($x, $y)")
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    super.onCancelled(gestureDescription)
                    android.util.Log.e("MyAccessibilityService", "Gesture cancelled/rejected at ($x, $y)")
                }
            }, null)
        } catch (e: Exception) {
            android.util.Log.e("MyAccessibilityService", "Failed to dispatch gesture click", e)
        }
    }

    companion object {
        private var instance: MyAccessibilityService? = null

        val activeInstance: MyAccessibilityService?
            get() = instance

        val isServiceRunning: Boolean
            get() = instance != null
    }
}
