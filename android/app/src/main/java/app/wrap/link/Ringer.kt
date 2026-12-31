package app.wrap.link

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import app.wrap.R

/** Rings so that a lost phone is found: as an alarm, which also sounds on silent, at full volume. Use from the main thread. */
class Ringer(private val c: Context) {
    private val audio = c.getSystemService(AudioManager::class.java); private val notes = c.getSystemService(NotificationManager::class.java)
    private val saved = c.getSharedPreferences("ringer", Context.MODE_PRIVATE)
    private val main = Handler(Looper.getMainLooper()); private val end = Runnable { stop() }
    private var player: MediaPlayer? = null

    init {
        notes.createNotificationChannel(NotificationChannel("ring", "Find my phone", NotificationManager.IMPORTANCE_HIGH).apply { setSound(null, null) })
        restore() // Android may have ended Wrap while it rang
    }

    fun start(stop: PendingIntent) {
        stop()
        // Written to disk first, so the alarm volume always comes back.
        saved.edit().putInt("volume", audio.getStreamVolume(AudioManager.STREAM_ALARM)).commit()
        runCatching { audio.setStreamVolume(AudioManager.STREAM_ALARM, audio.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0) }
        val how = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
        player = listOf(Settings.System.DEFAULT_RINGTONE_URI, Settings.System.DEFAULT_ALARM_ALERT_URI).firstNotNullOfOrNull { MediaPlayer.create(c, it, null, how, audio.generateAudioSessionId()) }?.apply { isLooping = true; start() }
        notes.notify(4, Notification.Builder(c, "ring").setSmallIcon(R.drawable.mark).setContentTitle("Your laptop is looking for this phone").setContentText("Tap to stop ringing")
            .setCategory(Notification.CATEGORY_ALARM).setVisibility(Notification.VISIBILITY_PUBLIC).setOngoing(true).setContentIntent(stop).setDeleteIntent(stop)
            .addAction(Notification.Action.Builder(null, "Stop ringing", stop).build()).build())
        main.postDelayed(end, 30_000)
    }
    fun stop() {
        main.removeCallbacks(end)
        player?.run { runCatching { stop() }; release() }; player = null
        notes.cancel(4); restore()
    }
    private fun restore() {
        val v = saved.getInt("volume", -1); if (v < 0) return
        runCatching { audio.setStreamVolume(AudioManager.STREAM_ALARM, v, 0) }; saved.edit().remove("volume").commit()
    }
}
