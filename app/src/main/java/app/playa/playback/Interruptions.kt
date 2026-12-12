package app.playa.playback

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import androidx.media3.common.util.UnstableApi

/**
 * When Playa steps aside. Music pauses for phone calls (ringing or talking) and alarms, and starts
 * again when they're over. It also pauses, and stays paused, when headphones are unplugged or a
 * Bluetooth or USB audio device disconnects. These happen whatever the settings say.
 *
 * With "Pause when other apps play" on, Playa also holds Android's audio focus while it plays:
 * another app starting music or a video pauses it (and it stays paused), something brief that asks
 * for the speaker pauses it until it's done, a navigation prompt only lowers it for a moment, and
 * other players pause when Playa starts. With it off, Playa plays alongside other apps.
 *
 * No permissions are needed: the call state comes from the audio mode, alarms from the list of
 * sounds playing on the phone, and disconnections from the audio devices list.
 */
@UnstableApi
class Interruptions(private val ctx: Context, private val p: VlcPlayer) {
    private val audio = ctx.getSystemService(AudioManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private var inCall = false
    private var alarm = false
    /** Playa paused itself for a call or alarm, so it resumes when that's over. */
    private var pausedByUs = false

    // ---- Audio focus (only with "Pause when other apps play") ----
    private var focusOn = false
    private var focus: android.media.AudioFocusRequest? = null
    /** Paused for something brief that wanted the speaker, so it starts again after. */
    private var pausedForFocus = false

    /** Turns audio focus on or off (the setting). */
    fun setFocus(on: Boolean) = main.post {
        focusOn = on
        if (!on) { release(); p.duck(false) } else if (p.playWhenReady) gain()
    }

    private fun gain() {
        if (!focusOn || focus != null) return
        val req = android.media.AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setWillPauseWhenDucked(false)
            .setOnAudioFocusChangeListener({ changed(it) }, main)
            .build()
        if (audio.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) focus = req
    }

    private fun release() { focus?.let { audio.abandonAudioFocusRequest(it) }; focus = null; pausedForFocus = false }

    private fun changed(change: Int) {
        when (change) {
            // Another app is playing now: pause, and stay paused.
            AudioManager.AUDIOFOCUS_LOSS -> { release(); p.duck(false); if (p.playWhenReady) p.pause() }
            // Something brief (an assistant, a voice message): pause until it's done.
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> if (p.playWhenReady) { pausedForFocus = true; p.pause() }
            // A navigation prompt or a notification: just quieter for a moment.
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> p.duck(true)
            AudioManager.AUDIOFOCUS_GAIN -> { p.duck(false); if (pausedForFocus) { pausedForFocus = false; p.play() } }
        }
    }

    fun start() {
        // Starting to play (by hand, or from the notification or headphones) takes the audio focus.
        p.addListener(object : androidx.media3.common.Player.Listener {
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) { if (playWhenReady) gain() }
        })
        // Calls: the audio mode changes to ringtone, in-call or in-communication (VoIP).
        audio.addOnModeChangedListener(ContextCompat.getMainExecutor(ctx)) { mode ->
            inCall = mode == AudioManager.MODE_RINGTONE || mode == AudioManager.MODE_IN_CALL ||
                mode == AudioManager.MODE_IN_COMMUNICATION || mode == AudioManager.MODE_CALL_SCREENING || mode == AudioManager.MODE_CALL_REDIRECT
            update()
        }
        // Alarms (and timers): something is playing with the alarm usage.
        audio.registerAudioPlaybackCallback(object : AudioManager.AudioPlaybackCallback() {
            override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>) {
                alarm = configs.any { it.audioAttributes.usage == AudioAttributes.USAGE_ALARM }
                update()
            }
        }, main)
        // Headphones unplugged, or Bluetooth audio dropped: Android's "becoming noisy".
        ContextCompat.registerReceiver(ctx, object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) { unplugged() }
        }, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), ContextCompat.RECEIVER_NOT_EXPORTED)
        // Also any headset, Bluetooth or USB output going away (some devices skip "becoming noisy").
        audio.registerAudioDeviceCallback(object : AudioDeviceCallback() {
            override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) {
                if (removed.any { it.isSink && it.type in personal }) unplugged()
            }
        }, main)
    }

    private val personal = setOf(
        AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER,
        AudioDeviceInfo.TYPE_BLE_BROADCAST, AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_HEARING_AID,
        AudioDeviceInfo.TYPE_LINE_ANALOG, AudioDeviceInfo.TYPE_LINE_DIGITAL, AudioDeviceInfo.TYPE_AUX_LINE,
    )

    private fun unplugged() = main.post {
        pausedByUs = false   // don't start again by itself after this
        if (p.playWhenReady) p.pause()
    }

    private fun update() = main.post {
        val busy = inCall || alarm
        if (busy && p.playWhenReady) { pausedByUs = true; p.pause() }
        else if (!busy && pausedByUs) { pausedByUs = false; p.play() }
    }
}
