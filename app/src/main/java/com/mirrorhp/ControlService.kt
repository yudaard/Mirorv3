package com.mirrorhp

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.nio.ByteBuffer

/** Menjalankan perintah dari pengendali, hanya selama sesi yang sudah diizinkan. */
class ControlService : AccessibilityService() {
    override fun onServiceConnected() { instance = this }
    override fun onDestroy() { instance = null; super.onDestroy() }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    @Suppress("DEPRECATION")
    private fun run(d: ByteArray) {
        if (State.channel == null) return
        when (d[0].toInt()) {
            12 -> {
                if (d.size != 10) return
                val m = android.util.DisplayMetrics()
                getSystemService(WindowManager::class.java).defaultDisplay.getRealMetrics(m)
                val fw = State.frameW.toFloat(); val fh = State.frameH.toFloat()
                if (fw <= 0f || fh <= 0f) return
                // Saat HP diputar, gambar diberi garis hitam di dalam bingkai rekaman
                val scale = minOf(fw / m.widthPixels, fh / m.heightPixels)
                val b = ByteBuffer.wrap(d, 2, 8)
                val x = ((b.float * fw - (fw - m.widthPixels * scale) / 2) / scale).coerceIn(0f, m.widthPixels - 1f)
                val y = ((b.float * fh - (fh - m.heightPixels * scale) / 2) / scale).coerceIn(0f, m.heightPixels - 1f)
                touch(d[1].toInt(), x, y)
            }
            6 -> if (d[1] >= 4) getSystemService(android.media.AudioManager::class.java).adjustStreamVolume(
                android.media.AudioManager.STREAM_MUSIC,
                if (d[1].toInt() == 4) android.media.AudioManager.ADJUST_RAISE else android.media.AudioManager.ADJUST_LOWER,
                android.media.AudioManager.FLAG_SHOW_UI) else performGlobalAction(when (d[1].toInt()) {
                1 -> GLOBAL_ACTION_BACK
                2 -> GLOBAL_ACTION_HOME
                else -> GLOBAL_ACTION_RECENTS
            })
            7, 8 -> {
                val field = rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return
                // Isi kolom sandi tersamar, jadi diganti, bukan disambung
                val old = if (field.isShowingHintText || field.isPassword) "" else field.text?.toString() ?: ""
                val new = if (d[0].toInt() == 8) old.dropLast(1) else old + String(d, 1, d.size - 1)
                field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, new)
                })
            }
        }
    }

    private var stroke: GestureDescription.StrokeDescription? = null
    private var lastX = 0f
    private var lastY = 0f
    private var nextX = 0f
    private var nextY = 0f
    private var active = false
    private var up = false
    private var busy = false
    private var generation = 0

    private fun touch(phase: Int, x: Float, y: Float) {
        if (phase == 3) {
            generation++
            stroke = null; active = false; up = false; busy = false
            val path = Path().apply { moveTo(x, y) }
            dispatchGesture(GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, 50)).build(), null, null)
            return
        }
        nextX = x; nextY = y
        if (phase == 0) {
            generation++
            stroke = null; lastX = x; lastY = y; active = true; up = false; busy = false
        } else if (phase == 2) up = true
        pump()
    }

    /** Mengirim potongan gerakan satu per satu agar jari di target mengikuti jari di pengendali. */
    private fun pump() {
        if (!active || busy) return
        val path = Path().apply { moveTo(lastX, lastY) }
        if (nextX != lastX || nextY != lastY) path.lineTo(nextX, nextY)
        val last = up
        val part = stroke?.continueStroke(path, 0, 40, !last)
            ?: GestureDescription.StrokeDescription(path, 0, 40, !last)
        stroke = part
        lastX = nextX; lastY = nextY
        busy = true
        if (last) active = false
        val mine = generation
        val callback = object : GestureResultCallback() {
            override fun onCompleted(g: GestureDescription?) {
                if (mine != generation) return
                busy = false
                if (up || nextX != lastX || nextY != lastY) pump()
            }
            override fun onCancelled(g: GestureDescription?) {
                if (mine == generation) { active = false; busy = false }
            }
        }
        if (!dispatchGesture(GestureDescription.Builder().addStroke(part).build(), callback, null)) {
            active = false; busy = false
        }
    }

    private fun lift() {
        if (active) { up = true; pump() }
    }

    companion object {
        @Volatile private var instance: ControlService? = null
        private val main = Handler(Looper.getMainLooper())
        fun release() { main.post { instance?.lift() } }
        fun handle(data: ByteArray) { main.post { runCatching { instance?.run(data) } } }
    }
}
