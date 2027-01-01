package app.wrap.link

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import app.wrap.power.FROM_LAPTOP
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaScannerConnection
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import app.wrap.MainActivity
import app.wrap.R
import app.wrap.files.Backup
import app.wrap.refreshWidgets
import app.wrap.monitor.Span
import app.wrap.monitor.loadData
import app.wrap.theme.size
import app.wrap.power.Shell
import kotlinx.coroutines.runBlocking
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Android stops the link when the phone restarts or Wrap is updated; this brings it back if a device is linked. */
class Restart : android.content.BroadcastReceiver() {
    override fun onReceive(c: android.content.Context, i: Intent) {
        val wait = goAsync()
        thread { try { runCatching { Core.begin(c); if (Core.go("status").getJSONArray("peers").length() > 0) LinkService.run(c.applicationContext) } } finally { wait.finish() } }
    }
}

/** Keeps the link alive while the app is closed, and acts on what the laptop sends. */
class LinkService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var ringer: Ringer
    private val onUnlock = object : android.content.BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) { Backup.look(); thread { refreshWidgets(this@LinkService) } } }
    /** Android says nothing about the phone's own hotspot or cable through the network callback. */
    private val onShare = object : android.content.BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) = tell(null) }
    @Volatile private var alive = true
    private lateinit var net: ConnectivityManager

    private val watch = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(n: Network, c: NetworkCapabilities) = tell(!c.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
        override fun onLinkPropertiesChanged(n: Network, p: LinkProperties) = tell(null)
        override fun onLost(n: Network) = tell(null)
    }
    private var metered = false
    private fun tell(m: Boolean?) {
        if (m != null) { if (m == metered) return; metered = m }
        thread { runCatching { Core.look(this@LinkService); Core.go("net", "metered" to metered) } }
    }

    override fun onBind(i: Intent?) = null
    override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
        if (i?.action == "stop") { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); return START_NOT_STICKY }
        if (i?.action == "quiet") ringer.stop()
        i?.action?.takeIf { it in listOf("lock", "ring", "ping") }?.let { job -> thread {
            val t = runCatching { Core.begin(this); kotlinx.coroutines.runBlocking { quick(job) } }.getOrElse { it.message ?: "The laptop could not be reached" }
            main.post { android.widget.Toast.makeText(this, t, android.widget.Toast.LENGTH_LONG).show() }
        } }
        return START_STICKY
    }

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("link", "Laptop link", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel("events", "Received files", NotificationManager.IMPORTANCE_DEFAULT))
        ringer = Ringer(this)
        registerReceiver(onUnlock, android.content.IntentFilter(Intent.ACTION_USER_PRESENT))
        startForeground(1, ongoing(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        net = getSystemService(ConnectivityManager::class.java)
        thread {
            runCatching { Core.begin(this) }.onFailure { stopSelf(); return@thread }
            net.registerDefaultNetworkCallback(watch)
            registerReceiver(onShare, android.content.IntentFilter("android.net.conn.TETHER_STATE_CHANGED"))
            thread { watchClipboard() }
            thread { watchHotspot() }
            thread { Backup.run(this) { alive } }
            while (alive) runCatching { Core.go("next_event", "ms" to 60000) }.onSuccess { if (it.has("e")) handle(it) }.onFailure { Thread.sleep(1000) }
        }
    }
    /** Android has no daily limit for the hotspot, so this looks once a minute, but only while a limit is set. */
    private fun watchHotspot() {
        var told = 0L
        while (alive) {
            val cap = runCatching { Core.go("setting", "k" to "ui_hot_cap").optString("v").toLongOrNull() }.getOrNull() ?: 0
            if (cap > 0) runCatching {
                val day = System.currentTimeMillis() / 86_400_000; val used = loadData(this, Span.DAY).hotspot
                if (used >= cap * 1_000_000) {
                    val off = Shell.state(this) == Shell.State.READY && runBlocking { Shell.service(this@LinkService) }.hotspot("stop", "") == "true"
                    if (off || told != day) getSystemService(NotificationManager::class.java).notify(5, Notification.Builder(this, "events").setSmallIcon(R.drawable.mark).setContentTitle("Hotspot limit reached")
                        .setContentText("${size(used)} used today." + if (off) " The hotspot was turned off." else " Turn the hotspot off to stop.").setAutoCancel(true).build())
                    told = day
                }
            }
            if (cap > 0) capSaved.tryAcquire(60, TimeUnit.SECONDS) else capSaved.acquire()
        }
    }
    /** Phone to laptop without a tap. Needs Shizuku: Android hides the clipboard from apps in the background. */
    private fun watchClipboard() {
        var watching = false
        while (alive) runCatching {
            if (!clipAuto() || Shell.state(this) != Shell.State.READY) { watching = false; Thread.sleep(30_000); return@runCatching }
            val s = runBlocking { Shell.service(this@LinkService) }
            if (!watching) { s.nextClip(0); watching = true } // forget copies made while this was off
            s.nextClip(15_000)?.let { if (clipAuto()) Core.go("clip", "text" to it) }
        }.onFailure { Thread.sleep(3000) }
    }
    override fun onDestroy() {
        alive = false; capSaved.release(); Backup.look()
        unregisterReceiver(onUnlock); ringer.stop()
        runCatching { net.unregisterNetworkCallback(watch) }; runCatching { unregisterReceiver(onShare) }
        super.onDestroy()
    }

    private fun act(action: String, code: Int) = PendingIntent.getService(this, code, Intent(this, LinkService::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE)
    private fun ongoing(): Notification = Notification.Builder(this, "link").setSmallIcon(R.drawable.mark).setContentTitle("Linked to your devices")
        .setContentText("Files and clipboard can arrive").setOngoing(true)
        .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
        .addAction(Notification.Action.Builder(null, "Send clipboard", PendingIntent.getActivity(this, 1, Intent(this, ClipActivity::class.java), PendingIntent.FLAG_IMMUTABLE)).build())
        .addAction(Notification.Action.Builder(null, "Turn off", act("stop", 2)).build()).build()

    private fun handle(e: org.json.JSONObject) {
        when (e.getString("e")) {
            "clip" -> main.post {
                val clip = ClipData.newPlainText(FROM_LAPTOP, e.getString("text"))
                // Only secrets are marked: keyboards such as Gboard keep marked text out of their clipboard.
                if (e.optBoolean("secret")) clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
                getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
            }
            "ring" -> main.post { if (e.optBoolean("on", true)) ringer.start(act("quiet", 5)) else ringer.stop() }
            "online" -> { Backup.look(); refreshWidgets(this) }
            "sent" -> if (e.getString("path").startsWith(Backup.dir.path + "/")) Backup.look()
            "received" -> {
                MediaScannerConnection.scanFile(this, arrayOf(e.getString("path")), null, null)
                getSystemService(NotificationManager::class.java).notify(3, Notification.Builder(this, "events").setSmallIcon(R.drawable.mark)
                    .setContentTitle("Received from laptop").setContentText(e.getString("name")).setAutoCancel(true)
                    .setContentIntent(PendingIntent.getActivity(this, 3, Intent(this, MainActivity::class.java).putExtra("tab", "link"), PendingIntent.FLAG_IMMUTABLE)).build())
            }
            "theme" -> { Core.themeVersion.value++; refreshWidgets(this) }
        }
    }

    companion object {
        /** Released when the hotspot limit was changed, so it counts at once. */
        val capSaved = Semaphore(0)
        fun run(c: Context) = runCatching { c.startForegroundService(Intent(c, LinkService::class.java)) }
    }
}
