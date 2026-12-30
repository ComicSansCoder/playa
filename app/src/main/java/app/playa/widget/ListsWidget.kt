package app.playa.widget

import app.playa.ui.accentOf
import app.playa.ui.mark as siteLabel
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.view.View
import android.widget.RemoteViews
import androidx.media3.common.util.UnstableApi
import app.playa.Incoming
import app.playa.MainActivity
import app.playa.PlayaApp
import app.playa.R
import app.playa.data.PlaylistSummary
import app.playa.data.SharedList
import app.playa.importer.SharedSync
import app.playa.ui.staticArt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Home-screen widget with Home's two tabs: PLAYLISTS (pinned first, in Home's order, with the
 * automatic lists) and SYNC. Tap a list to open it, its ▶ to play it.
 */
@UnstableApi
class ListsWidget : AppWidgetProvider() {
    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) = later(ctx, ids)

    override fun onReceive(ctx: Context, i: Intent) {
        super.onReceive(ctx, i)
        if (i.action != TAB) return
        val id = i.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, 0); if (id == 0) return
        prefs(ctx).edit().putBoolean("sync_$id", i.getBooleanExtra(SYNC, false)).apply()
        later(ctx, intArrayOf(id))
    }

    /** The lists are read and drawn off the main thread; the broadcast stays open until they're shown. */
    private fun later(ctx: Context, ids: IntArray) {
        val done = goAsync()
        PlayaApp.get(ctx).scope.launch { try { ids.forEach { render(ctx.applicationContext, it, always = true) } } finally { done?.finish() } }
    }

    override fun onDeleted(ctx: Context, ids: IntArray) { prefs(ctx).edit().apply { ids.forEach { remove("sync_$it") } }.apply() }

    companion object {
        private const val TAB = "app.playa.widget.TAB"
        private const val SYNC = "sync"
        private fun prefs(ctx: Context) = ctx.getSharedPreferences("lists_widget", Context.MODE_PRIVATE)
        private fun offline(ctx: Context) = PlayaApp.get(ctx).settings.offlineOnly.value
        /** Synced lists aren't shown offline, as on Home. */
        fun showsSync(ctx: Context, id: Int) = prefs(ctx).getBoolean("sync_$id", false) && !offline(ctx)

        /** Keeps the widgets in step with the playlists, their order and their art. */
        @OptIn(FlowPreview::class)
        fun follow(app: PlayaApp) {
            val s = app.settings
            combine(app.db.dao().playlists(), app.db.dao().sharedLists(), app.starred,
                combine(s.pinned, s.playlistSort, s.sharedSort, s.offlineOnly, combine(app.pictures.made, app.db.dao().starKeys()) { a, b -> a to b }) { a -> a.toList() },
                combine(s.folderPlaylists, s.artStyle("library"), s.artStyle("online"), s.artStyle("auto")) { a -> a.toList() }) { a -> a.toList() }
                .debounce(1500).onEach {
                    AppWidgetManager.getInstance(app).getAppWidgetIds(ComponentName(app, ListsWidget::class.java)).forEach { render(app, it) }
                }.launchIn(app.scope)
        }

        /** What each widget shows, to tell whether it changed. */
        private val drawn = java.util.concurrent.ConcurrentHashMap<Int, String>()
        /** [always]: Android asked for it (a new widget, or the launcher started again). */
        private suspend fun render(ctx: Context, id: Int, always: Boolean = false) = withContext(Dispatchers.IO) {
            val sync = showsSync(ctx, id)
            val v = RemoteViews(ctx.packageName, R.layout.lists_widget)
            v.setTextColor(R.id.lw_playlists, if (sync) DIM else INK); v.setTextColor(R.id.lw_sync, if (sync) INK else DIM)
            v.setTextViewText(R.id.lw_playlists, if (sync) "PLAYLISTS" else "PLAYLISTS ▾"); v.setTextViewText(R.id.lw_sync, if (sync) "SYNC ▾" else "SYNC")
            v.setViewVisibility(R.id.lw_sync, if (offline(ctx)) View.GONE else View.VISIBLE)
            fun tab(on: Boolean) = PendingIntent.getBroadcast(ctx, id * 2 + (if (on) 1 else 0),
                Intent(ctx, ListsWidget::class.java).setAction(TAB).putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id).putExtra(SYNC, on),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            v.setOnClickPendingIntent(R.id.lw_playlists, tab(false)); v.setOnClickPendingIntent(R.id.lw_sync, tab(true))
            v.setTextViewText(R.id.lw_empty, if (sync) "Nothing synced yet" else "No playlists yet")
            v.setEmptyView(R.id.lw_grid, R.id.lw_empty)
            // Everything goes in one update: tabs, lists and pictures always match.
            val lists = Lists(ctx)
            val items = runCatching { lists.items(sync) }.onFailure { android.util.Log.w("Playa", "widget", it) }.getOrNull() ?: return@withContext
            // Only sent if something on it changed: a whole new grid jumps back to its top.
            val now = "$sync ${offline(ctx)} " + items.joinToString("\n") { "${it.key}|${it.name}|${it.sub}|${lists.look(it)}" }
            if (!always && drawn[id] == now) return@withContext
            val rows = runCatching { items.map { it.key to lists.view(it) } }.onFailure { android.util.Log.w("Playa", "widget", it) }.getOrNull() ?: return@withContext
            v.setRemoteAdapter(R.id.lw_grid, RemoteViews.RemoteCollectionItems.Builder().setHasStableIds(true).setViewTypeCount(1)
                .apply { rows.forEach { (k, row) -> addItem(k.hashCode().toLong(), row) } }.build())
            // Each square fills in which list. It can be changed, as filling in needs, but only names Playa's own screen.
            v.setPendingIntentTemplate(R.id.lw_grid, PendingIntent.getActivity(ctx, 100, Intent(ctx, MainActivity::class.java),
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            AppWidgetManager.getInstance(ctx).updateAppWidget(id, v)
            drawn[id] = now
        }
        private const val INK = 0xFFFFFFFF.toInt()
        private const val DIM = 0x99FFFFFF.toInt()
    }
}

/** The lists each tab shows, and how one looks. */
@UnstableApi
private class Lists(private val ctx: Context) {
    /** [label]: the site a synced list is from, on its picture, as in the app. */
    class Item(val key: String, val name: String, val sub: String, val kind: String, val label: String? = null)
    private var stars = emptySet<String>()
    private val app = PlayaApp.get(ctx)

    /** Android limits how much a widget's pictures may take together; [MOST] fit with room to spare. */
    suspend fun items(sync: Boolean): List<Item> { stars = app.db.dao().starKeysOnce().toSet(); return (if (sync) synced() else playlists()).take(MOST) }

    private suspend fun playlists(): List<Item> {
        val s = app.settings
        val all = app.db.dao().playlists().first()
        val sorted = when (s.playlistSort.value) {
            "Modified" -> all.sortedByDescending { maxOf(it.modifiedAt, it.createdAt) }
            "A–Z" -> all.sortedBy { it.name.lowercase() }
            else -> all.sortedWith(compareByDescending<PlaylistSummary> { it.playedAt }.thenByDescending { it.modifiedAt })
        }.map { Item("pl:${it.id}", it.name, "", if (it.online) "online" else "library") }
        val auto = listOf(Item("auto:most", "Most played", "", "auto"), Item("auto:starred", "Starred tracks", "", "auto"))
        val rows = sorted + auto
        val pinned = s.pinned.value; val byKey = rows.associateBy { it.key }
        return pinned.mapNotNull { byKey[it] } + rows.filterNot { it.key in pinned }
    }

    private suspend fun synced(): List<Item> {
        val all = app.db.dao().sharedListsOnce()
        return when (app.settings.sharedSort.value) {
            "Added" -> all.sortedByDescending { it.createdAt }
            "A–Z" -> all.sortedBy { it.name.lowercase() }
            else -> all.sortedWith(compareByDescending<SharedList> { it.fresh > 0 }.thenByDescending { maxOf(it.playedAt, it.createdAt) })
        }.let { l -> val pinned = app.settings.pinned.value; pinned.mapNotNull { k -> l.firstOrNull { "sh:${it.id}" == k } } + l.filterNot { "sh:${it.id}" in pinned } }
            .map { Item("sh:${it.id}", it.name, when { it.fresh > 0 -> "+${it.fresh} new ●"; it.error != null && it.checkedAt == 0L -> "Couldn't read it"; else -> "" }, "sync", siteLabel(it.service)) }
    }

    /** What its picture depends on, beside its name. */
    fun look(i: Item): String = (if (i.kind == "sync") app.shared.artFile(i.key.substringAfter(':').toLong()).lastModified().toString()
        else app.settings.artStyle(i.kind).value + app.pictures.at(i.key) + app.settings.offlineOnly.value) + (i.key in app.settings.pinned.value) + (i.key in stars) + app.settings.accent.value

    private fun art(i: Item): Bitmap = marked(i, picture(i))
    private fun picture(i: Item): Bitmap {
        if (i.kind == "sync") {
            val f = app.shared.artFile(i.key.substringAfter(':').toLong())
            BitmapFactory.decodeFile(f.path)?.let { return Bitmap.createScaledBitmap(it, ART, ART, false) }
        }
        val dots = app.settings.offlineOnly.value
        app.pictures.bitmap(i.key, dots)?.let { return Bitmap.createScaledBitmap(it, ART, ART, !dots) }
        return staticArt(app.settings, i.name, i.kind, ART)
    }

    /** The marks the app puts on it: ▼ pinned, ★ starred, and the site a synced one is from. */
    private fun marked(i: Item, pic: Bitmap): Bitmap {
        val pin = i.key in app.settings.pinned.value; val star = i.key in stars
        if (!pin && !star && i.label == null) return pic
        val out = pic.copy(Bitmap.Config.ARGB_8888, true); val c = android.graphics.Canvas(out)
        val back = android.graphics.Paint().apply { color = 0xCC000000.toInt() }
        val ink = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { typeface = ctx.resources.getFont(R.font.plex_serif_bold); textSize = 24f }
        fun put(text: String, right: Boolean, bottom: Boolean, colour: Int, size: Float) {
            ink.color = colour; ink.textSize = size; ink.letterSpacing = if (bottom) 0.1f else 0f
            val w = ink.measureText(text) + 14; val h = size * 1.35f
            val x = if (right) ART - w else 0f; val y = if (bottom) ART - h else 0f
            c.drawRect(x, y, x + w, y + h, back); c.drawText(text, x + 7, y + size * 1.02f, ink)
        }
        val accent = accentOf(app.settings.accent.value)
        if (pin) put("▼", false, false, accent, 20f)
        if (star) put("★", true, false, accent, 24f)
        i.label?.let { put(it, false, true, 0xFFEDEBE6.toInt(), 17f) }
        return out
    }

    fun view(i: Item): RemoteViews {
        val v = RemoteViews(ctx.packageName, R.layout.lists_widget_item)
        v.setImageViewBitmap(R.id.li_art, art(i).copy(Bitmap.Config.RGB_565, false))
        v.setTextViewText(R.id.li_name, i.name); v.setTextViewText(R.id.li_sub, i.sub)
        v.setViewVisibility(R.id.li_sub, if (i.sub.isEmpty()) View.GONE else View.VISIBLE)
        v.setContentDescription(R.id.li_art, "Open ${i.name}"); v.setContentDescription(R.id.li_play, "Play ${i.name}")
        for (part in intArrayOf(R.id.li_art, R.id.li_name, R.id.li_sub)) v.setOnClickFillInIntent(part, Intent().putExtra(Incoming.LIST, i.key))
        v.setOnClickFillInIntent(R.id.li_play, Intent().putExtra(Incoming.LIST, i.key).putExtra(Incoming.PLAY, true))
        return v
    }

    private companion object {
        /** Pixels a side: a multiple of the pictures' 64, so their dots stay square. */
        const val ART = 192
        const val MOST = 120
    }
}
