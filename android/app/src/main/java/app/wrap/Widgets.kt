package app.wrap

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.util.Log
import android.view.View
import android.widget.RemoteViews
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import app.wrap.link.*
import app.wrap.monitor.*
import app.wrap.theme.*
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Home screen widgets, in the colours of the saved design. Android draws them, so they are plain layouts filled in from here. */
abstract class Widget(private val layout: Int) : AppWidgetProvider() {
    abstract fun fill(c: Context, v: RemoteViews, l: Look)
    override fun onUpdate(c: Context, m: AppWidgetManager, ids: IntArray) {
        val wait = goAsync()
        thread { try { runCatching { draw(c, m, ids) }.onFailure { Log.w("Wrap", it) } } finally { wait.finish() } }
    }
    fun draw(c: Context, m: AppWidgetManager, ids: IntArray) = m.updateAppWidget(ids, build(c))
    /** Blocks. */
    fun build(c: Context): RemoteViews {
        val l = runCatching { Core.begin(c); Look.of(Core.go("theme_get")) }.getOrDefault(Look())
        val v = RemoteViews(c.packageName, layout)
        v.setColorStateList(R.id.root, "setBackgroundTintList", tint(l.surface))
        fill(c, v, l); return v
    }
    protected fun tint(c: Color): ColorStateList = ColorStateList.valueOf(c.toArgb())
    protected fun open(c: Context, page: String): PendingIntent = PendingIntent.getActivity(c, page.hashCode(), Intent(c, MainActivity::class.java).putExtra("tab", page), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
}

class LaptopWidget : Widget(R.layout.widget_laptop) {
    override fun fill(c: Context, v: RemoteViews, l: Look) {
        val p = runCatching { Core.go("status").getJSONArray("peers").objects() }.getOrDefault(emptyList()).let { a -> a.firstOrNull { it.getBoolean("online") } ?: a.firstOrNull() }
        val on = p?.getBoolean("online") == true
        v.setTextViewText(R.id.title, p?.getString("name") ?: "No laptop linked"); v.setTextColor(R.id.title, l.text.toArgb())
        v.setTextViewText(R.id.sub, if (p == null) "Tap to link one" else if (on) "Connected" else "Not connected"); v.setTextColor(R.id.sub, (if (on) l.accent else l.dim).toArgb())
        v.setOnClickPendingIntent(R.id.root, open(c, "link"))
        for ((row, some) in listOf(R.id.row1, R.id.row2).zip(listOf(l.actions.take(4), l.actions.drop(4).take(4)))) {
            v.removeAllViews(row); v.setViewVisibility(row, if (some.isEmpty()) View.GONE else View.VISIBLE)
            for (a in some) v.addView(row, RemoteViews(c.packageName, R.layout.widget_button).apply {
                setTextViewText(R.id.button, ACTIONS[a]?.removeSuffix(" laptop")); setTextColor(R.id.button, l.text.toArgb()); setColorStateList(R.id.button, "setBackgroundTintList", tint(l.line)); setOnClickPendingIntent(R.id.button, tap(c, a))
            })
        }
    }
    private fun tap(c: Context, a: String): PendingIntent {
        val code = a.hashCode(); val fixed = PendingIntent.FLAG_IMMUTABLE
        fun page(i: Intent) = PendingIntent.getActivity(c, code, i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), fixed)
        return when (a) {
            "lock", "ring", "ping" -> PendingIntent.getForegroundService(c, code, Intent(c, LinkService::class.java).setAction(a), fixed)
            "unlock" -> page(Intent(c, UnlockActivity::class.java)); "clipboard" -> page(Intent(c, ClipActivity::class.java)); "tether" -> page(Intent("android.settings.TETHER_SETTINGS"))
            else -> open(c, when (a) { "send_files" -> "files"; "touchpad" -> "control"; "usb", "webcam" -> "access"; else -> a })
        }
    }
}

class TodayWidget : Widget(R.layout.widget_today) {
    override fun fill(c: Context, v: RemoteViews, l: Look) {
        val data = if (canReadUsage(c)) runCatching { loadData(c, Span.DAY) }.getOrNull() else null
        val b = battery(c); val m = ram(c); val (all, free) = storage()
        fun row(name: Int, value: Int, label: String, text: String) { v.setTextViewText(name, label); v.setTextColor(name, l.dim.toArgb()); v.setTextViewText(value, text); v.setTextColor(value, l.text.toArgb()) }
        row(R.id.data_name, R.id.data, "Data today", data?.run { size(wifi + mobile + hotspot) } ?: "Allow access")
        row(R.id.mobile_name, R.id.mobile, "Mobile data", data?.let { size(it.mobile) } ?: "Allow access")
        row(R.id.battery_name, R.id.battery, if (b.charging) "Charging" else "Battery", "%d%%, %.0f °C".format(b.level, b.temp))
        row(R.id.memory_name, R.id.memory, "Memory used", "${m.used * 100 / m.total}%")
        row(R.id.storage_name, R.id.storage, "Storage free", "${size(free)} of ${size(all)}")
        v.setOnClickPendingIntent(R.id.root, open(c, "usage"))
    }
}

private val KINDS = listOf(LaptopWidget(), TodayWidget())
/** Draws the widgets that are on the home screen again. Blocks, and costs nothing when there are none. */
fun refreshWidgets(c: Context) {
    val m = AppWidgetManager.getInstance(c)
    for (k in KINDS) m.getAppWidgetIds(ComponentName(c, k.javaClass)).takeIf { it.isNotEmpty() }?.let { runCatching { k.draw(c, m, it) }.onFailure { e -> Log.w("Wrap", e) } }
}

@Composable
fun WidgetsScreen() {
    val c = LocalContext.current; val nav = LocalNav.current
    Page("Widgets", true) {
        for ((k, t, s) in listOf(Triple(KINDS[0], "Laptop", "Your home buttons, up to 8. Choose them in Design."), Triple(KINDS[1], "Today", "Data, battery, memory and storage")))
            Panel {
                Line(t, "", s)
                val shown by produceState<RemoteViews?>(null) { value = withContext(Dispatchers.IO) { runCatching { k.build(c) }.onFailure { Log.w("Wrap", it) }.getOrNull() } }
                shown?.let { v -> AndroidView({ android.widget.FrameLayout(it) }, Modifier.padding(vertical = 10.dp).fillMaxWidth().height(if (k is TodayWidget) 170.dp else 190.dp)) { f -> f.removeAllViews(); f.addView(v.apply(f.context, f)) } }
                Act("Add to home screen", strong = true) { val m = AppWidgetManager.getInstance(c); if (!m.isRequestPinAppWidgetSupported || !m.requestPinAppWidget(ComponentName(c, k.javaClass), null, null)) nav.say("Touch and hold the home screen, then choose Widgets and Wrap.") }
            }
        Note("Widgets use your design's colours. They refresh when you unlock the phone, when the laptop connects, and every 30 minutes.")
    }
}
