package com.metrolist.flotante

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

class MediaListenerService : NotificationListenerService() {

    companion object {
        var currentTitle: String = ""
        var currentArtist: String = ""
        var songStartTimeMs: Long = 0L
        var onSongChanged: ((String, String) -> Unit)? = null
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val pkg = sbn?.packageName ?: return
        val extras = sbn.notification?.extras ?: return
        val isMedia = sbn.notification.category == Notification.CATEGORY_TRANSPORT ||
                pkg.contains("metrolist", ignoreCase = true)
        if (!isMedia) return

        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim() ?: return
        val artist = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim() ?: ""

        if (title.isNotEmpty() && (title != currentTitle || artist != currentArtist)) {
            currentTitle = title
            currentArtist = artist
            songStartTimeMs = System.currentTimeMillis()
            onSongChanged?.invoke(title, artist)
        }
    }
}
