package com.metrolist.flotante

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.*
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class LyricLine(val timeSec: Double, val original: String, val translated: String)

class FloatingLyricsService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var overlayView: View
    private lateinit var tvSongTitle: TextView
    private lateinit var tvOriginal: TextView
    private lateinit var tvTranslated: TextView

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var syncedLines: List<LyricLine> = emptyList()
    private var syncJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate() {
        super.onCreate()
        startForegroundNotif()

        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        overlayView = LayoutInflater.from(this).inflate(R.layout.overlay_lyrics, null)

        tvSongTitle = overlayView.findViewById(R.id.tvSongTitle)
        tvOriginal = overlayView.findViewById(R.id.tvOriginal)
        tvTranslated = overlayView.findViewById(R.id.tvTranslated)

        overlayView.findViewById<TextView>(R.id.btnCloseOverlay).setOnClickListener {
            stopSelf()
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
        overlayView.setOnTouchListener { _, event ->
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
                    windowManager.updateViewLayout(overlayView, params)
                    true
                }
                else -> false
            }
        }

        windowManager.addView(overlayView, params)

        MediaListenerService.onSongChanged = { title, artist ->
            fetchAndTranslate(title, artist)
        }

        if (MediaListenerService.currentTitle.isNotEmpty()) {
            fetchAndTranslate(MediaListenerService.currentTitle, MediaListenerService.currentArtist)
        }
    }

    private fun startForegroundNotif() {
        val channelId = "subs_flotante_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(channelId, "Subtítulos Flotantes", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
        val notif = NotificationCompat.Builder(this, channelId)
            .setContentTitle("Subs Flotantes activos")
            .setContentText("Traduciendo letras de Metrolist")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .build()
        startForeground(101, notif)
    }

    private fun fetchAndTranslate(title: String, artist: String) {
        syncJob?.cancel()
        tvSongTitle.text = if (artist.isNotEmpty()) "$title - $artist" else title
        tvOriginal.text = "Buscando letra..."
        tvTranslated.text = ""

        scope.launch {
            val lines = withContext(Dispatchers.IO) { loadLyricsFromApi(title, artist) }
            if (lines.isEmpty()) {
                tvOriginal.text = "Sin letra disponible"
                tvTranslated.text = ""
                return@launch
            }
            syncedLines = lines
            startSyncLoop()
        }
    }

    private fun startSyncLoop() {
        syncJob = scope.launch {
            while (isActive && syncedLines.isNotEmpty()) {
                val elapsedSec = (System.currentTimeMillis() - MediaListenerService.songStartTimeMs) / 1000.0
                var current = syncedLines.first()
                for (line in syncedLines) {
                    if (elapsedSec >= line.timeSec) current = line else break
                }
                tvOriginal.text = current.original
                tvTranslated.text = current.translated
                delay(400)
            }
        }
    }

    private fun loadLyricsFromApi(title: String, artist: String): List<LyricLine> {
        return try {
            val q = URLEncoder.encode("$title $artist", "UTF-8")
            val conn = URL("https://lrclib.net/api/search?q=$q").openConnection() as HttpURLConnection
            conn.connectTimeout = 8000
            conn.readTimeout = 8000
            val jsonStr = conn.inputStream.bufferedReader().readText()
            val arr = JSONArray(jsonStr)
            if (arr.length() == 0) return emptyList()

            val first = arr.getJSONObject(0)
            val synced = first.optString("syncedLyrics", "")
            val plain = first.optString("plainLyrics", "")

            val parsed = mutableListOf<Pair<Double, String>>()
            if (synced.isNotBlank()) {
                val regex = Regex("\\[(\\d{2}):(\\d{2})\\.(\\d{2,3})\\](.*)")
                for (raw in synced.lines()) {
                    val m = regex.find(raw.trim()) ?: continue
                    val min = m.groupValues[1].toDouble()
                    val sec = m.groupValues[2].toDouble()
                    val ms = m.groupValues[3].padEnd(3, '0').toDouble() / 1000.0
                    val text = m.groupValues[4].trim()
                    if (text.isNotEmpty()) parsed.add(Pair(min * 60 + sec + ms, text))
                }
            } else if (plain.isNotBlank()) {
                plain.lines().map { it.trim() }.filter { it.isNotEmpty() }.forEachIndexed { idx, line ->
                    parsed.add(Pair(idx * 3.5, line))
                }
            }

            if (parsed.isEmpty()) return emptyList()
            val joinedOrig = parsed.joinToString("\n") { it.second }
            val translatedLines = translateText(joinedOrig).lines()

            parsed.mapIndexed { i, pair ->
                LyricLine(pair.first, pair.second, translatedLines.getOrElse(i) { "" })
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun translateText(text: String): String {
        val q = URLEncoder.encode(text, "UTF-8")
        val url = URL("https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl=es&dt=t&q=$q")
        val conn = url.openConnection() as HttpURLConnection
        conn.setRequestProperty("User-Agent", "Mozilla/5.0")
        val resp = conn.inputStream.bufferedReader().readText()
        val outer = JSONArray(resp).getJSONArray(0)
        val sb = StringBuilder()
        for (i in 0 until outer.length()) {
            sb.append(outer.getJSONArray(i).getString(0))
        }
        return sb.toString()
    }

    override fun onDestroy() {
        super.onDestroy()
        syncJob?.cancel()
        scope.cancel()
        MediaListenerService.onSongChanged = null
        if (::overlayView.isInitialized) windowManager.removeView(overlayView)
    }
}
