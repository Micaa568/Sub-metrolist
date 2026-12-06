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
    private val pending = ConcurrentHashMap.newKeySet<String>()
    private var lastLine = ""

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
        val activeLineTargetY = (screenHeight * 0.31).toInt()

        val visibleLines = mutableListOf<Pair<Int, String>>()
        collectLyricsNodes(root, activeLineTargetY, screenHeight, visibleLines)
        if (visibleLines.isEmpty()) return

        val toTranslate = visibleLines.map { it.second }.distinct().filter {
            !cache.containsKey(it) && !pending.contains(it)
        }
        if (toTranslate.isNotEmpty()) {
            preTranslateBatch(toTranslate)
        }

        val activeText = visibleLines.minByOrNull { it.first }?.second ?: return
        if (activeText != lastLine) {
            lastLine = activeText
            tvOriginal.text = activeText
            tvTranslated.text = cache[activeText] ?: "Traduciendo..."
        } else if (cache.containsKey(activeText) && tvTranslated.text != cache[activeText]) {
            tvTranslated.text = cache[activeText]
        }
    }

    private fun collectLyricsNodes(
        node: AccessibilityNodeInfo?,
        targetY: Int,
        screenH: Int,
        out: MutableList<Pair<Int, String>>
    ) {
        if (node == null) return
        val raw = node.text?.toString()?.trim()?.replace("\n", " ")
        if (!raw.isNullOrEmpty() && raw.length in 2..160) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (rect.top > screenH * 0.14 && rect.bottom < screenH * 0.58) {
                val ignored = raw.equals("Metrolist", true) ||
                        raw.equals("Pausar", true) ||
                        raw.equals("Reproducir", true) ||
                        raw.equals("Sincronizado con Metrolist", true) ||
                        raw.matches(Regex("""\d{1,2}:\d{2}"""))
                if (!ignored) {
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

    private fun preTranslateBatch(lines: List<String>) {
        lines.forEach { pending.add(it) }
        scope.launch {
            val results = withContext(Dispatchers.IO) {
                val map = mutableMapOf<String, String>()
                try {
                    val joined = lines.joinToString("\n")
                    val translatedLines = translateOnline(joined).lines()
                    if (translatedLines.size == lines.size) {
                        lines.forEachIndexed { idx, orig ->
                            val tr = translatedLines[idx].trim()
                            if (tr.isNotEmpty()) map[orig] = tr
                        }
                    } else {
                        for (orig in lines) {
                            val tr = translateOnline(orig).trim()
                            if (tr.isNotEmpty()) map[orig] = tr
                        }
                    }
                } catch (_: Exception) {
                }
                map
            }
            lines.forEach { pending.remove(it) }
            cache.putAll(results)
            if (cache.containsKey(lastLine)) {
                tvTranslated.text = cache[lastLine]
            }
        }
    }

    private fun translateOnline(text: String): String {
        return try {
            val q = URLEncoder.encode(text, "UTF-8")
            val url = URL("https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl=es&dt=t&q=$q")
            val conn = url.openConnection() as HttpURLConnection
            conn.connectTimeout = 5000
            conn.readTimeout = 5000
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
