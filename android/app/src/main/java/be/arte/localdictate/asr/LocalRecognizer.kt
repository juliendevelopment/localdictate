package be.arte.localdictate.asr

import be.arte.localdictate.audio.PcmFramer
import be.arte.localdictate.audio.SegmentPadder
import be.arte.localdictate.audio.SpeechSplitter
import be.arte.localdictate.audio.TimedSpeech
import be.arte.localdictate.models.ModelFiles
import com.k2fsa.sherpa.onnx.*
import java.io.File

/**
 * Handles are owned by one service; decode is serialized by the pipeline's sole ASR consumer.
 *
 * Greedy search, as on Linux. v0.3.9 used modified beam search (4 paths) so the user's hotwords could bias
 * decoding, but with this model and sherpa-onnx 2.0.1 it silently drops whole sentences at the end of long
 * segments: replayed on the host (21 November 2026), 2 of 29 VAD segments of about 17 s lost their last sentence
 * (14 words, about 4 s) that greedy search kept, and adding silence after the segment made other segments gain
 * words instead. The maintainer reported a missing final sentence on 1–2 minute dictations. Losing dictated text
 * is worse than a missed name, so hotwords are no longer used; replacements still apply to the decoded text.
 */
class LocalRecognizer(private val files: ModelFiles) : AutoCloseable {
    private var recognizer: OfflineRecognizer? = null
    fun load() {
        recognizer = OfflineRecognizer(assetManager = null, config = OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = 16_000, featureDim = 128),
            modelConfig = OfflineModelConfig(
                transducer = OfflineTransducerModelConfig(
                    encoder = path("encoder.int8.onnx"), decoder = path("decoder.int8.onnx"),
                    joiner = path("joiner.int8.onnx")),
                tokens = path("tokens.txt"), modelType = "nemo_transducer", provider = "cpu",
                numThreads = 2, debug = false),
            decodingMethod = "greedy_search"))
    }
    fun recognize(samples: FloatArray, vocabulary: Vocabulary = Vocabulary.EMPTY): String {
        val decoder = checkNotNull(recognizer)
        val stream = decoder.createStream()
        return try {
            stream.acceptWaveform(samples, 16_000)
            decoder.decode(stream)
            // Result is a JVM value object, without a native release API (javap checked).
            vocabulary.apply(decoder.getResult(stream).text)
        } finally { stream.release() }
    }
    fun segmenter(): SileroSegmenter = SileroSegmenter(files.vadFile)
    override fun close() { recognizer?.release(); recognizer = null }
    private fun path(name: String) = File(files.parakeetDir, name).absolutePath
}

class SileroSegmenter(file: File) : SpeechSegmenter, AutoCloseable {
    private val vad = Vad(assetManager = null, config = VadModelConfig(
        sileroVadModelConfig = SileroVadModelConfig(model = file.absolutePath,
            threshold = 0.5f, minSilenceDuration = 0.4f, minSpeechDuration = 0.25f,
            // Long enough that continuous speech is rarely cut inside a word; Parakeet decodes 20 s easily.
            windowSize = 512, maxSpeechDuration = 20f),
        sampleRate = 16_000, numThreads = 1, provider = "cpu", debug = false))
    private val framer = PcmFramer()
    private val padder = SegmentPadder()
    private var speechStart = -1L
    override fun accept(samples: FloatArray): List<FloatArray> = acceptTimed(samples).map { it.samples }
    fun acceptTimed(samples: FloatArray): List<TimedSpeech> {
        val result = mutableListOf<TimedSpeech>()
        padder.write(samples)
        framer.accept(samples) { frame ->
            vad.acceptWaveform(frame)
            drain(result)
            if (vad.isSpeechDetected()) {
                if (speechStart < 0L) speechStart = (framer.sampleCount - frame.size).coerceAtLeast(0L)
                if (speechStart < padder.emittedEnd) speechStart = padder.emittedEnd
            } else {
                speechStart = -1L
            }
        }
        return result
    }
    override fun finish(): List<FloatArray> = finishTimed().map { it.samples }
    fun finishTimed(): List<TimedSpeech> {
        val result = mutableListOf<TimedSpeech>()
        framer.finish { vad.acceptWaveform(it); drain(result) }
        vad.flush()
        drain(result)
        speechStart = -1L
        return result
    }
    override fun preview(minSamples: Int, maxSamples: Int): FloatArray? {
        if (!vad.isSpeechDetected() || speechStart < 0L) return null
        val count = (padder.written - speechStart).coerceAtLeast(0L).toInt()
        if (count < minSamples) return null
        return padder.peek(speechStart, count, maxSamples)
    }
    private fun drain(result: MutableList<TimedSpeech>) {
        while (!vad.empty()) {
            val speech = vad.front()
            vad.pop()
            val count = (minOf(speech.start + speech.samples.size, framer.sampleCount) - speech.start)
                .coerceAtLeast(0).toInt()
            // Real captured audio around the segment (never the zero padding of the last frame). Segments longer
            // than the VAD maximum do happen on continuous speech; they are split, never rejected.
            var offset = 0
            for (length in SpeechSplitter.lengths(speech.samples, count)) {
                padder.widenTimed(speech.start.toLong() + offset, length)?.let { result += it }
                offset += length
            }
        }
    }
    override fun close() = vad.release()
}
