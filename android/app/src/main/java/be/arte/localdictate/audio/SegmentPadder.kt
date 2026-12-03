package be.arte.localdictate.audio

data class TimedSpeech(val startSample: Long, val samples: FloatArray)

/**
 * Keeps the recent captured audio by absolute sample index and widens each VAD speech segment with a margin
 * before and after it. The VAD ends a segment exactly where silence starts, which clips soft word endings
 * and the first syllable after a pause. Margins never overlap the previous segment, so no word is decoded twice.
 */
class SegmentPadder(
    rate: Int = 16_000,
    private val before: Int = rate * 3 / 10,
    private val after: Int = rate * 3 / 10,
    capacity: Int = rate * 60, // Holds a whole over-long VAD segment (see SpeechSplitter) plus its margins.
) {
    init { require(before >= 0 && after >= 0 && capacity > 0) }
    private val ring = FloatArray(capacity)
    var written: Long = 0
        private set
    var emittedEnd: Long = 0L
        private set

    fun write(samples: FloatArray) {
        var offset = 0
        while (offset < samples.size) {
            val position = (written % ring.size).toInt()
            val count = minOf(ring.size - position, samples.size - offset)
            samples.copyInto(ring, position, offset, offset + count)
            offset += count
            written += count
        }
    }

    /** Audio for the speech segment [start, start + length), widened by the margins that are still available, with start sample. */
    fun widenTimed(start: Long, length: Int): TimedSpeech? {
        val from = maxOf(start - before, emittedEnd, written - ring.size, 0L)
        val to = minOf(start + length + after, written)
        if (to <= from) return null
        emittedEnd = to
        return TimedSpeech(from, slice(from, to))
    }

    /** Reads an in-progress utterance with its pre-roll margin without advancing [emittedEnd]. */
    fun peek(start: Long, length: Int, maxLength: Int = 12 * 16_000): FloatArray? {
        val to = minOf(start + length, written)
        val from = maxOf(start - before, emittedEnd, written - ring.size, to - maxLength, 0L)
        if (to <= from) return null
        return slice(from, to)
    }

    private fun slice(from: Long, to: Long): FloatArray {
        val result = FloatArray((to - from).toInt())
        var index = from
        var offset = 0
        while (index < to) {
            val position = (index % ring.size).toInt()
            val count = minOf(ring.size - position, (to - index).toInt())
            ring.copyInto(result, offset, position, position + count)
            offset += count
            index += count
        }
        return result
    }

    /** Audio for the speech segment [start, start + length), widened by the margins that are still available. */
    fun widen(start: Long, length: Int): FloatArray = widenTimed(start, length)?.samples ?: FloatArray(0)
}
