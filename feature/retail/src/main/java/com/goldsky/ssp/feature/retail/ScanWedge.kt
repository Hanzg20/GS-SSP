package com.goldsky.ssp.feature.retail

/**
 * Tells a USB / Bluetooth barcode scanner in keyboard mode ("wedge") from a person
 * typing on a hardware keyboard: a scanner types the whole code a few ms per key
 * and ends it with Enter (or Tab); a person is far slower.
 *
 * Pure logic, no Android: the activity feeds it each key from a physical keyboard
 * and holds the key events back while [holding] is true. When a code ends it
 * gets the code; when the keys stop without an Enter it replays what it held, so
 * typing on a keyboard still reaches the focused field, only a moment later.
 */
class ScanWedge(
    /** Longest pause between two keys of one scan. BT scanners can be ~30 ms per key. */
    val maxGapMs: Long = 60,
    /** Shorter "codes" are someone pressing a key and Enter quickly. */
    val minLength: Int = 4
) {
    private val buf = StringBuilder()
    private var lastAt = Long.MIN_VALUE
    /** Keys taken since the run began (chars and modifiers like Shift), so the caller can replay them. */
    var held = 0
        private set

    val holding: Boolean get() = held > 0

    /** The run is over if the next key comes later than this. */
    fun expired(now: Long): Boolean = holding && now - lastAt > maxGapMs

    /** A printable character (0 for a modifier such as Shift, which is held but adds nothing). */
    fun key(c: Char?, now: Long) {
        if (c != null && c >= ' ') buf.append(c)
        held++
        lastAt = now
    }

    /**
     * Enter / Tab. Returns the scanned code (the caller swallows everything it held
     * and this key), or null: not a scan, the caller replays what it held and lets
     * this key through.
     */
    fun end(now: Long): String? {
        val code = buf.toString().trim()
        val fast = holding && now - lastAt <= maxGapMs
        reset()
        return if (fast && code.length >= minLength) code else null
    }

    /** Drops the run (after a replay, or when a non-character key comes). */
    fun reset() {
        buf.setLength(0)
        held = 0
        lastAt = Long.MIN_VALUE
    }
}
