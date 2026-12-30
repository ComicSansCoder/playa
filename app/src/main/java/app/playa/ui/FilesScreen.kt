package app.playa.ui

import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.sharp.Folder
import androidx.compose.material.icons.sharp.InsertDriveFile
import androidx.compose.material.icons.sharp.MusicNote
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A file or folder inside one of the chosen music folders. */
data class Doc(val tree: String, val id: String, val name: String, val dir: Boolean, val size: Long, val modified: Long) {
    val uri: Uri get() = DocumentsContract.buildDocumentUriUsingTree(Uri.parse(tree), id)
    val audio get() = !dir && name.substringAfterLast('.', "").lowercase() in AUDIO
    companion object {
        val AUDIO = setOf("mp3", "m4a", "mp4", "aac", "flac", "ogg", "oga", "opus", "wav", "aif", "aiff", "wma", "alac", "ape", "wv", "mka", "webm", "dsf")
    }
}

/** Where the file manager is: the chosen folders (empty), or a folder path inside one. */
private object FilesState {
    val path = mutableStateListOf<Doc>()
    /** Cut items waiting to be pasted, each with the folder it came from. */
    val clipboard = mutableStateListOf<Pair<Doc, Doc>>()
}

/**
 * The music folders as files: rename, move (cut and paste), new folder, delete, and rename by
 * the naming script. Only the folders chosen in Settings are visible.
 */
@UnstableApi
@Composable
fun FilesScreen() {
    val a = LocalActions.current
    val app = a.app
    val cr = app.contentResolver
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val folders by app.settings.musicFolders.collectAsStateWithLifecycle()
    val script by app.settings.namingScript.collectAsStateWithLifecycle()
    val libraryFolder by app.settings.libraryFolder.collectAsStateWithLifecycle()
    val st = FilesState
    val here = st.path.lastOrNull()
    var items by remember { mutableStateOf<List<Doc>>(emptyList()) }
    var reload by remember { mutableIntStateOf(0) }
    val selected = remember { mutableStateListOf<Doc>() }
    var busy by remember { mutableStateOf<String?>(null) }
    var renaming by remember { mutableStateOf<Doc?>(null) }
    var creating by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<List<Doc>?>(null) }
    var scriptPlan by remember { mutableStateOf<List<Pair<Doc, String>>?>(null) }
    var menu by remember { mutableStateOf(false) }

    fun children(d: Doc): List<Doc> = runCatching {
        val cols = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED)
        cr.query(DocumentsContract.buildChildDocumentsUriUsingTree(Uri.parse(d.tree), d.id), cols, null, null, null)?.use { c ->
            buildList { while (c.moveToNext()) add(Doc(d.tree, c.getString(0), c.getString(1) ?: "?", c.getString(2) == Document.MIME_TYPE_DIR, c.getLong(3), c.getLong(4))) }
        }.orEmpty().filterNot { it.name.startsWith(".") }.sortedWith(compareBy({ !it.dir }, { it.name.lowercase() }))
    }.getOrDefault(emptyList())

    fun roots() = folders.map { t -> val id = DocumentsContract.getTreeDocumentId(Uri.parse(t)); Doc(t, id, app.tagWriter.rootName(t), true, 0, 0) }

    LaunchedEffect(here, reload, folders) {
        selected.clear()
        items = withContext(Dispatchers.IO) { if (here == null) roots() else children(here) }
    }
    /** After changing files: list again and let the library catch up (moved files keep their playlists). */
    fun changed() { reload++; app.library.refresh() }

    fun run(label: String, work: suspend () -> String) {
        busy = label
        // On the app's scope: leaving the page doesn't stop a move or a delete half way.
        app.scope.launch {
            try { val msg = withContext(Dispatchers.IO) { work() }; a.snack(msg) }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { a.offer("$label didn't work: ${why(e)}", "Retry") { run(label, work) } }
            finally { busy = null; changed() }
        }
    }

    /** Every audio file in [docs], looking inside folders. */
    fun audioIn(docs: List<Doc>): List<Doc> = docs.flatMap { if (it.dir) audioIn(children(it)) else if (it.audio) listOf(it) else emptyList() }

    Column(Modifier.fillMaxSize()) {
        // Where we are, as a path you can tap back along.
        Row(Modifier.fillMaxWidth().padding(horizontal = EDGE), verticalAlignment = Alignment.CenterVertically) {
            Text("Folders", style = Type.action.copy(color = if (here == null) P.ink else P.accent),
                modifier = Modifier.tap { st.path.clear() }.padding(vertical = 10.dp))
            Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                st.path.forEachIndexed { i, d ->
                    Text(" / ", style = Type.meta)
                    Text(d.name, style = Type.nameSmall.copy(color = if (i == st.path.lastIndex) P.ink else P.accent), maxLines = 1,
                        modifier = Modifier.tap { while (st.path.size > i + 1) st.path.removeAt(st.path.lastIndex) }.padding(vertical = 10.dp))
                }
            }
        }
        // What can be done here, or to the selection.
        Row(Modifier.fillMaxWidth().padding(horizontal = EDGE), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (selected.isNotEmpty()) {
                Text("${selected.size} selected", style = Type.meta)
                Spacer(Modifier.weight(1f))
                if (selected.size == 1) LinkText("Rename") { renaming = selected.first() }
                LinkText("Cut") { here?.let { p -> st.clipboard.clear(); st.clipboard.addAll(selected.map { it to p }) }; a.snack("Now open the folder it goes in, and tap Paste."); selected.clear() }
                MoreButton(listOf(
                        "Rename by script" to {
                            val pick = selected.toList()
                            busy = "Reading tags"
                            scope.launch {
                                try { scriptPlan = withContext(Dispatchers.IO) { audioIn(pick).map { d -> d to runCatching { app.tagWriter.scriptTarget(d.uri, script, libraryFolder) }.getOrElse { "stays as it is: ${why(it)}" } } } }
                                catch (e: kotlinx.coroutines.CancellationException) { throw e }
                                catch (e: Exception) { a.offer("The tags couldn't be read: ${why(e)}", "Rescan") { app.library.refresh() } }
                                finally { busy = null }
                            }
                        },
                        // A folder as an automatic playlist: everything in it, kept up to date.
                        *(selected.singleOrNull()?.takeIf { it.dir }?.let { d ->
                            val path = d.id.substringAfter(':')
                            val on = path in app.settings.folderPlaylists.value
                            arrayOf((if (on) "✓ Playlist" else "Playlist") to {
                                app.settings.setFolderPlaylist(path, !on); selected.clear()
                                if (on) a.undoable("${d.name} is no longer a playlist") { app.settings.setFolderPlaylist(path, true) }
                                else a.offer("${d.name} is now a playlist on Home", "Open") { a.nav.push(Route.AutoPlaylist("folder:$path")) }
                            })
                        } ?: emptyArray()),
                        "Delete" to { deleting = selected.toList() },
                        "Unselect" to { selected.clear() },
                    ), Modifier.offset(x = EDGE))
            } else if (here != null) {
                LinkText("New") { creating = true }
                if (st.clipboard.isNotEmpty()) {
                    LinkText("Paste") {
                        val target = here; val moves = st.clipboard.toList(); st.clipboard.clear()
                        run("Moving") {
                            var ok = 0
                            for ((d, from) in moves) runCatching { DocumentsContract.moveDocument(cr, d.uri, from.uri, target.uri) }.onSuccess { if (it != null) ok++ }
                            if (ok == moves.size) "Moved $ok" else if (ok == 0) error("Android refused the move; the folder may be on another drive") else "Moved $ok of ${moves.size}; the rest are where they were"
                        }
                    }
                    LinkText("Cancel", color = P.graphite) { st.clipboard.clear() }
                }
            }
        }
        Rule()
        busy?.let {
            Loading(it, Modifier.padding(horizontal = EDGE))
        }
        val addFolder = rememberAddFolder()
        if (folders.isEmpty()) Empty("No music folders yet. Pick the one with your music in it.", "Choose") { addFolder() }
        if (here != null && items.isEmpty() && busy == null) Empty("This folder is empty.", "Back") { st.path.removeLastOrNull() }
        val listState = androidx.compose.foundation.lazy.rememberLazyListState()
        LazyColumn(Modifier.fillMaxSize().snakeRail(listState), state = listState) {
            items(items, key = { it.tree + it.id }) { d ->
                val sel = d in selected
                Row(Modifier.fillMaxWidth().background(if (sel) P.ink.copy(alpha = 0.12f) else Color.Transparent)
                    .tapOrHold(
                        onTap = {
                            when {
                                selected.isNotEmpty() && here != null -> if (sel) selected.remove(d) else selected.add(d)
                                d.dir -> st.path.add(d)
                                d.audio -> app.library.library.value.songs.firstOrNull { it.uri == d.uri.toString() }?.let { t -> a.play(listOf(t), 0) }
                                    ?: a.offer("Playa hasn't read this file into the library yet.", "Rescan") { app.library.refresh() }
                            }
                        },
                        // The chosen folders themselves can't be renamed or moved, only what's inside.
                        onHold = { if (here != null) { haptic.performHapticFeedback(HapticFeedbackType.LongPress); if (sel) selected.remove(d) else selected.add(d) } },
                    ).padding(horizontal = EDGE, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(when { sel -> Icons.Sharp.Folder.takeIf { d.dir } ?: Icons.Sharp.MusicNote; d.dir -> Icons.Sharp.Folder; d.audio -> Icons.Sharp.MusicNote; else -> Icons.Sharp.InsertDriveFile },
                        null, Modifier.size(22.dp), tint = when { sel -> P.accent; d.dir -> P.ink; d.audio -> P.graphite; else -> P.hairline })
                    Column(Modifier.weight(1f).padding(start = 14.dp)) {
                        Text(d.name, style = Type.name.copy(color = if (d.dir || d.audio) P.ink else P.graphite), maxLines = 2, overflow = TextOverflow.Ellipsis)
                        if (!d.dir) Text("%.1f MB".format(d.size / 1_048_576.0), style = Type.meta)
                    }
                    if (sel) Tick(true)
                }
            }
        }
    }

    renaming?.let { d ->
        NamePopup("RENAME", d.name) { n ->
            renaming = null
            if (n != null && n != d.name) run("Renaming") { DocumentsContract.renameDocument(cr, d.uri, n); "Renamed to $n" }
        }
    }
    if (creating) NamePopup("NEW FOLDER", "") { n ->
        creating = false
        val parent = here
        if (n != null && parent != null) run("Creating") { DocumentsContract.createDocument(cr, parent.uri, Document.MIME_TYPE_DIR, n); "Made $n" }
    }
    deleting?.let { list ->
        Popup({ deleting = null }) {
            val dirs = list.count { it.dir }
            Text(if (list.size == 1) "DELETE ${if (dirs == 1) "THIS FOLDER" else "THIS FILE"}?" else "DELETE ${list.size} ITEMS?", style = Type.kicker)
            Text((if (dirs > 0) "Folders are deleted with everything in them. " else "") + "This can't be undone.", style = Type.body)
            Text(list.take(6).joinToString("\n") { (if (it.dir) "▸ " else "") + it.name } + if (list.size > 6) "\n…" else "", style = Type.nameSmall, modifier = Modifier.padding(vertical = 6.dp))
            PopupButtons {
                LinkText("Cancel", color = P.graphite) { deleting = null }
                LinkText("Delete") {
                    deleting = null
                    run("Deleting") {
                        val ok = list.count { runCatching { DocumentsContract.deleteDocument(cr, it.uri) }.getOrDefault(false) }
                        if (ok == list.size) (if (ok == 1) "Deleted" else "Deleted $ok") else if (ok == 0) error("Android refused; the files may be in use or protected") else "Deleted $ok of ${list.size}; the rest are still there"
                    }
                }
            }
        }
    }
    scriptPlan?.let { plan ->
        val root = app.tagWriter.rootName(libraryFolder)
        Popup({ scriptPlan = null }) {
            Text("RENAME ${plan.size} ${if (plan.size == 1) "FILE" else "FILES"} BY SCRIPT", style = Type.kicker)
            if (root.isNotBlank()) Text("Into $root", style = Type.meta)
            LazyColumn(Modifier.heightIn(max = 320.dp).padding(vertical = 6.dp)) {
                items(plan) { (d, to) ->
                    Text(d.name, style = Type.nameSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("→ $to", style = Type.nameSmall.copy(color = P.ink), modifier = Modifier.padding(bottom = 6.dp))
                }
            }
            PopupButtons {
                LinkText("Cancel", color = P.graphite) { scriptPlan = null }
                LinkText("Rename", enabled = plan.isNotEmpty()) {
                    scriptPlan = null
                    val emptied = st.path.lastOrNull()
                    run("Renaming by script") {
                        var ok = 0
                        val parents = mutableSetOf<String>()
                        for ((d, _) in plan) runCatching { app.tagWriter.renameByScript(d.uri, script, libraryFolder) }.onSuccess { ok++; parents += d.id.substringBeforeLast('/') }
                        // Folders left empty by the move are removed, as Picard does.
                        var removed = 0
                        if (emptied != null) for (p in parents.sortedByDescending { it.length }) {
                            val doc = Doc(emptied.tree, p, "", true, 0, 0)
                            if (p != DocumentsContract.getTreeDocumentId(Uri.parse(emptied.tree)) && children(doc).isEmpty())
                                if (runCatching { DocumentsContract.deleteDocument(cr, doc.uri) }.getOrDefault(false)) removed++
                        }
                        "Renamed $ok of ${plan.size}" + if (removed > 0) ", removed $removed empty ${if (removed == 1) "folder" else "folders"}" else ""
                    }
                    // The folder we were in may be gone now.
                    if (emptied != null) st.path.clear()
                }
            }
        }
    }
}


/** What went wrong with a file, in words; Android often gives none. */
private fun why(e: Throwable) = when (e) {
    is SecurityException -> "Playa may not change this folder. Choose it again in Settings."
    is java.io.FileNotFoundException -> "the file isn't there any more."
    else -> (e.message?.takeIf { it.isNotBlank() } ?: "Android gave no reason").trimEnd('.') + "."
}
