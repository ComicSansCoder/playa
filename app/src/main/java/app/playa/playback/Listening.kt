package app.playa.playback

/** How a song was left. */
enum class Verdict { /** Heard to its end (and really heard, not jumped to). */ DONE, /** Left after a proper listen. */ LEFT, /** Turned down: hardly any of it was heard, wherever in the song that was. */ SKIPPED }

/**
 * One song being listened to: the time it was really heard, apart from where in it the player is.
 * Jumping to the middle and leaving ten seconds later is ten seconds heard.
 */
class Listening(private val lengthMs: Long, private var pos: Long, private var at: Long) {
    var heard = 0L; private set
    private var length = lengthMs
    /** The furthest it was heard. */
    private var far = 0L

    /** The player is at [now] in the song, at [clock]. What it moved since the last time counts as heard, unless it was a jump. */
    fun tick(clock: Long, now: Long, length: Long = 0) {
        if (length > 0) this.length = length
        val moved = now - pos; val passed = clock - at
        // Twice as fast is still listening (the speed can be turned up); anything further is a jump.
        if (moved in 0..(passed * 2 + 700)) { heard += moved; far = maxOf(far, now) }
        pos = now; at = clock
    }

    /** Enough of it to count as a listen: 30 seconds, or half of a song shorter than a minute. */
    val counts get() = heard >= if (length in 1 until 60_000) length / 2 else 30_000

    /** What leaving it now says. */
    fun verdict(): Verdict = when {
        length > 0 && heard * 2 >= length && far >= length - maxOf(12_000, length / 10) -> Verdict.DONE
        heard < 30_000 && (length <= 0 || heard * 2 < length) -> Verdict.SKIPPED
        else -> Verdict.LEFT
    }
}
