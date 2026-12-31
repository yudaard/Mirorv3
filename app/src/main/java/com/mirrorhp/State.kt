package com.mirrorhp

import android.os.Handler
import android.os.Looper
import java.util.concurrent.LinkedBlockingQueue

object State {
    const val PORT = 47800
    const val TYPE = "_mirrorhp._tcp."
    @Volatile var status = "Belum terhubung"
    @Volatile var targetOn = false
    @Volatile var asking = false
    @Volatile var autoAsk = false
    @Volatile var channel: Channel? = null
    val answer = LinkedBlockingQueue<Boolean>()
    @Volatile var consentCode = 0
    @Volatile var consent: android.content.Intent? = null
    val player = Player()
    @Volatile var frameW = 0
    @Volatile var frameH = 0
    @Volatile var viewOnly = false
    val chatLog = java.util.Collections.synchronizedList(mutableListOf<String>())
    var onChange: (() -> Unit)? = null
    private val main = Handler(Looper.getMainLooper())

    fun set(text: String) { status = text; refresh() }
    fun refresh() { main.post { onChange?.invoke() } }
}
