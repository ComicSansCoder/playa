package app.playa.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.util.UnstableApi
import app.playa.data.Settings

private const val MAX_DB = 12f

/** "60", "1k", "14k" for a band's frequency. */
private fun hz(f: Float) = if (f >= 1000) (if (f % 1000 == 0f) "${(f / 1000).toInt()}k" else "%.1fk".format(f / 1000)) else f.toInt().toString()

/**
 * The equaliser: one slider per band of libVLC's ten (−12 to +12 dB, 0 in the middle), on or off,
 * Flat and your own presets. Sliders change the sound as they move and are saved when let go.
 */
@UnstableApi
@Composable
fun EqualizerPopup(onClose: () -> Unit) {
    val a = LocalActions.current
    val s = a.app.settings
    val freqs = remember { a.app.player.equalizerBands }
    val n = freqs.size
    val on by s.eqOn.collectAsStateWithLifecycle()
    val saved by s.eqBands.collectAsStateWithLifecycle()
    val presetText by s.eqPresets.collectAsStateWithLifecycle()
    val presets = remember(presetText, n) { Settings.EqText.presets(presetText, n) }
    val bands = remember(saved, n) { mutableStateListOf(*Settings.EqText.bands(saved, n).toTypedArray()) }
    var naming by remember { mutableStateOf<String?>(null) }   // "new", or the preset being renamed
    fun same(x: FloatArray) = x.size == bands.size && x.indices.all { kotlin.math.abs(x[it] - bands[it]) < 0.05f }
    val current = presets.entries.firstOrNull { same(it.value) }?.key ?: if (bands.all { kotlin.math.abs(it) < 0.05f }) "Flat" else null
    // Moving a slider turns the equaliser on.
    fun live() { if (!on) s.setEqOn(true); a.app.player.setEqualizer(bands.toFloatArray()) }
    fun keep() = s.setEqBands(bands.toFloatArray())
    fun load(b: FloatArray) { b.forEachIndexed { i, v -> bands[i] = v }; keep(); if (!on) s.setEqOn(true) }

    Popup(onClose) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("EQUALISER", style = Type.kicker, modifier = Modifier.weight(1f))
            Text(current ?: "Custom", style = Type.meta, modifier = Modifier.padding(end = 6.dp))
            Check(on) { s.setEqOn(it) }
        }
        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            freqs.forEachIndexed { i, f ->
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text((if (bands[i] > 0) "+" else "") + "%.0f".format(bands[i]), style = Type.meta.copy(fontSize = 11.sp, color = if (on) P.ink else P.graphite))
                    BandSlider(bands[i], on, Modifier.width(26.dp).height(190.dp), onMove = { bands[i] = it; live() }, onDone = { keep() })
                    Text(hz(f), style = Type.meta.copy(fontSize = 10.sp), textAlign = TextAlign.Center)
                }
            }
        }
        androidx.compose.foundation.layout.FlowRow {
            (listOf("Flat") + presets.keys).forEach { name ->
                val chosen = name == current
                Text(name, style = Type.action.copy(color = if (chosen) P.onAccent else P.graphite), maxLines = 1,
                    modifier = Modifier.padding(3.dp).border(1.dp, if (chosen) P.accent else P.hairline).background(if (chosen) P.accent else Color.Transparent)
                        .tap { load(if (name == "Flat") FloatArray(n) else presets.getValue(name)) }.padding(horizontal = 10.dp, vertical = 6.dp))
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (current == null) LinkText("Save as…") { naming = "new" }
            if (current != null && current != "Flat") {
                LinkText("Rename", color = P.graphite) { naming = current }
                LinkText("Delete", color = P.graphite) { s.setEqPresets(presets.filterKeys { it != current }); a.snack("Deleted $current") }
            }
            Spacer(Modifier.weight(1f))
            LinkText("Done", color = P.graphite) { onClose() }
        }
        Text("ReplayGain", style = Type.meta, modifier = Modifier.padding(top = 6.dp))
        Switcher(listOf("Off", "Track", "Album"), s.replayGain.collectAsStateWithLifecycle().value) { s.setReplayGain(it) }
    }
    naming?.let { was ->
        NamePopup(if (was == "new") "SAVE PRESET" else "RENAME PRESET", if (was == "new") "" else was) { name0 ->
            naming = null
            val name = name0?.trim()?.take(30)?.ifBlank { null } ?: return@NamePopup
            if (name == "Flat") return@NamePopup a.snack("Flat is already there")
            val next = LinkedHashMap<String, FloatArray>()
            presets.forEach { (k, v) -> if (k == was) next[name] = v else if (k != name) next[k] = v }
            if (was == "new") next[name] = bands.toFloatArray()
            s.setEqPresets(next); a.snack(if (was == "new") "Saved $name" else "Renamed to $name")
        }
    }
}

/** A vertical slider for one band: drag or tap; 0 dB is the middle line, the bar grows up or down from it. A tick at each dB. */
@Composable
private fun BandSlider(value: Float, enabled: Boolean, modifier: Modifier, onMove: (Float) -> Unit, onDone: () -> Unit) {
    val haptic = LocalHapticFeedback.current
    val v by rememberUpdatedState(value)
    fun at(y: Float, h: Float) = (((h / 2 - y) / (h / 2)) * MAX_DB).coerceIn(-MAX_DB, MAX_DB).let { Math.round(it * 2) / 2f }
    fun set(nv: Float) { if (nv != v) { if (nv.toInt() != v.toInt() || nv == 0f) haptic.performHapticFeedback(HapticFeedbackType.SegmentTick); onMove(nv) } }
    val c = if (enabled) P.accent else P.graphite
    val line = P.hairline; val ink = P.ink
    Canvas(modifier
        .pointerInput(Unit) { detectTapGestures(onDoubleTap = { set(0f); onDone() }, onTap = { set(at(it.y, size.height.toFloat())); onDone() }) }
        .pointerInput(Unit) { detectVerticalDragGestures(onDragEnd = onDone, onDragCancel = onDone) { ch, _ -> ch.consume(); set(at(ch.position.y, size.height.toFloat())) } }) {
        val w = size.width; val h = size.height; val mid = h / 2
        drawRect(line, Offset(w / 2 - 1f, 0f), Size(2f, h))
        drawRect(ink.copy(alpha = 0.4f), Offset(w * 0.2f, mid - 1f), Size(w * 0.6f, 2f))
        val y = mid - (value / MAX_DB) * mid
        drawRect(c, Offset(w / 2 - 3f, minOf(y, mid)), Size(6f, kotlin.math.abs(mid - y)))
        drawRect(c, Offset(0f, y - 5f), Size(w, 10f))
    }
}
