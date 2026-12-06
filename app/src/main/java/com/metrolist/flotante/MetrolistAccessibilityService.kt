package com.metrolist.flotante

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import kotlinx.coroutines.*
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

class MetrolistAccessibilityService : AccessibilityService() {

    private lateinit var windowManager: WindowManager
    private var overlayView: View? = null
    private lateinit var tvSongTitle: TextView
    private lateinit var tvOriginal: TextView
    private lateinit var tvTranslated: TextView

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val cache = ConcurrentHashMap<String, String>()
    private var lastLine = ""
    private var translateJob: Job? = null

    @SuppressLint("ClickableViewAccessibility")
    override fun onServiceConnected() {
        super.onServiceConnected()
        if (!Settings.canDrawOverlays(this)) return

        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        val view = LayoutInflater.from(this).inflate(R.layout.overlay_lyrics, null)
        overlayView = view

        tvSongTitle = view.findViewById(R.id.tvSongTitle)
        tvOriginal = view.findViewById(R.id.tvOriginal)
        tvTranslated = view.findViewById(R.id.tvTranslated)

        tvSongTitle.text = "Sincronizado con Metrolist"
        tvOriginal.text = "Abre la letra en Metrolist"

        view.findViewById<TextView>(R.id.btnCloseOverlay).setOnClickListener {
            view.visibility = View.GONE
        }

        val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else
            WindowManager.LayoutParams.TYPE_PHONE

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            layoutType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = 140
        }

        var initX = 0
        var initY = 0
        var touchX = 0f
        var touchY = 0f
        view.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initX = params.x
                    initY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = initX + (event.rawX - touchX).toInt()
                    params.y = initY + (event.rawY - touchY).toInt()
                    windowManager.updateViewLayout(view, params)
                    true
                }
                else -> false
            }
        }

        windowManager.addView(view, params)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val view = overlayView ?: return
        val pkg = event?.packageName?.toString() ?: return
        if (!pkg.contains("metrolist", ignoreCase = true)) return

        if (view.visibility != View.VISIBLE) view.visibility = View.VISIBLE

        val root = rootInActiveWindow ?: return
        val screenHeight = resources.displayMetrics.heightPixels
        val centerTargetY = (screenHeight * 0.36).toInt()

        val candidates = mutableListOf<Pair<Int, String>>()
        collectLyricsNodes(root, centerTargetY, screenHeight, candidates)

        val activeText = candidates.minByOrNull { it.first }?.second ?: return
        if (activeText != lastLine) {
            lastLine = activeText
            updateSubtitle(activeText)
        }
    }

    private fun collectLyricsNodes(
        node: AccessibilityNodeInfo?,
        targetY: Int,
        screenH: Int,
        out: MutableList<Pair<Int, String>>
    ) {
        if (node == null) return
        val raw = node.text?.toString()?.trim()
        if (!raw.isNullOrEmpty() && raw.length in 2..140) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (rect.top > screenH * 0.12 && rect.bottom < screenH * 0.62) {
                val isUiLabel = raw.equals("Pausar", true) || raw.equals("Reproducir", true) ||
                        raw.matches(Regex("""\d{1,2}:\d{2}"""))
                if (!isUiLabel) {
                    val centerY = (rect.top + rect.bottom) / 2
                    val distance = kotlin.math.abs(centerY - targetY)
                    out.add(Pair(distance, raw))
                }
            }
        }
        for (i in 0 until node.childCount) {
            collectLyricsNodes(node.getChild(i), targetY, screenH, out)
        }
    }

    private fun updateSubtitle(line: String) {
        tvOriginal.text = line
        val cached = cache[line]
        if (cached != null) {
            tvTranslated.text = cached
            return
        }
        tvTranslated.text = "..."
        translateJob?.cancel()
        translateJob = scope.launch {
            val translated = withContext(Dispatchers.IO) { translateOnline(line) }
            if (translated.isNotBlank()) {
                cache[line] = translated
                if (lastLine == line) tvTranslated.text = translated
            }
        }
    }

    private fun translateOnline(text: String): String {
        return try {
            val q = URLEncoder.encode(text, "UTF-8")
            val url = URL("https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl=es&dt=t&q=$q")
            val conn = url.openConnection() as HttpURLConnection
            conn.connectTimeout = 4000
            conn.readTimeout = 4000
            conn.setRequestProperty("User-Agent", "Mozilla/5.0")
            val resp = conn.inputStream.bufferedReader().readText()
            val outer = JSONArray(resp).getJSONArray(0)
            val sb = StringBuilder()
            for (i in 0 until outer.length()) {
                sb.append(outer.getJSONArray(i).getString(0))
            }
            sb.toString()
        } catch (e: Exception) {
            ""
        }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
        overlayView?.let { windowManager.removeView(it) }
    }
}
