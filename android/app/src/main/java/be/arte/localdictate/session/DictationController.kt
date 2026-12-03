package be.arte.localdictate.session

import android.app.Application
import android.content.Context
import be.arte.localdictate.asr.Vocabulary
import be.arte.localdictate.asr.VocabularyStore
import be.arte.localdictate.insertion.PrivateClipboard
import be.arte.localdictate.models.ModelManager
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File

enum class Phase { OFF, LOADING, ARMED, RECORDING, PROCESSING }
enum class Use { PREPARATION, ARMED, RECOVERY, MEETING }

/** Mutual exclusion includes cancellation/IO unwinding, loading, capture and final paste. */
class UseGate {
    private var owner: Use? = null
    @Synchronized fun acquire(use: Use): Boolean {
        if (owner != null) return false
        owner = use
        return true
    }
    @Synchronized fun release(use: Use) { check(owner == use); owner = null }
}
data class DictationState(
    val phase: Phase = Phase.OFF,
    val preparing: Boolean = false,
    val recovering: Boolean = false,
    val meetingBusy: Boolean = false,
    val modelsReady: Boolean = false,
    val preparation: String = "Modèles non préparés — environ 670 Mo à télécharger, 1,5 Go libres requis.",
    val progress: Float? = null,
    val transcript: String = "",
    val message: String = "Aucune écoute automatique. Armez la bulle depuis cet écran, puis touchez-la dans le champ cible.",
    val durationMs: Long = 0,
    val error: String? = null,
    val history: List<String> = emptyList(),
    /** Weekly word count and dictated time, newest week first. */
    val stats: List<WeekStats> = emptyList(),
    /** Short outcome shown under the bubble after a dictation that was not inserted. */
    val notice: String? = null,
    /** True once the microphone delivered its first audio in the current dictation. */
    val micLive: Boolean = false,
    /** Numbers only (delays, levels, segment counts) of the last dictation; memory only, reset at the next tap. */
    val diagnostic: String? = null,
    /** The user's words, as typed (see [Vocabulary]). */
    val vocabulary: String = "",
    /** Microphone kept open this long after ✓ (see [StopDelay]); ✕ and disarming close it at once. */
    val stopDelayMs: Long = StopDelay.DEFAULT_MS,
    /** Live unsegmented utterance while speaking (memory only, cleared when segmented or stopped). */
    val livePartial: String = "",
    /** Shows progressive subtitles above the centered dictation pill while speaking. */
    val showSubtitles: Boolean = true,
)

class DictationController(private val app: Application) {
    val models = ModelManager(app)
    val journal = TranscriptJournal(File(app.filesDir, "dictation/transcript.dat"))
    val historyStore = DictationHistory(File(app.filesDir, "dictation/history.dat"))
    val statsStore = DictationStats(File(app.filesDir, "dictation/stats.dat"))
    val vocabularyStore = VocabularyStore(File(app.filesDir, "dictation/vocabulary.txt"))
    /** Parsed list read by the services at the start of a dictation or a transcription (memory, no I/O on the tap). */
    @Volatile var vocabulary: Vocabulary = Vocabulary.EMPTY
        private set
    private val preferences = app.getSharedPreferences("settings", Context.MODE_PRIVATE)
    val gate = UseGate()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var preparationJob: Job? = null
    var service: DictationService? = null
        internal set
    private val mutable = MutableStateFlow(DictationState(modelsReady = models.isReady()))
    val state = mutable.asStateFlow()
    init {
        runCatching { historyStore.read() }.onSuccess { items -> update { it.copy(history = items) } }
        runCatching { vocabularyStore.read() }.onSuccess { text ->
            vocabulary = Vocabulary.parse(text)
            update { it.copy(vocabulary = text) }
        }
        runCatching { StopDelay.clamp(preferences.getLong(STOP_DELAY, StopDelay.DEFAULT_MS)) }
            .onSuccess { delay -> update { it.copy(stopDelayMs = delay) } }
        runCatching { preferences.getBoolean(SHOW_SUBTITLES, true) }
            .onSuccess { enabled -> update { it.copy(showSubtitles = enabled) } }
        runCatching { statsStore.read() }.onSuccess { weeks -> update { it.copy(stats = weeks) } }
        runCatching { journal.read() }.onSuccess { record ->
            update { it.copy(transcript = record.text, message = when {
                record.interrupted -> "Dictée interrompue : texte reconnu récupéré. Le son en attente est perdu. Aucun collage automatique après reprise."
                record.insertionAttempted -> "Texte récupéré. Une insertion a déjà été tentée : vérifiez le champ avant de copier."
                record.text.isNotEmpty() -> "Transcription locale récupérée. Copiez puis effacez pour une nouvelle dictée."
                else -> it.message
            }) }
        }.onFailure { update { state -> state.copy(error = "Récupération illisible : effacez explicitement pour recommencer.") } }
    }
    fun update(change: (DictationState) -> DictationState) = mutable.update(change)
    fun prepare() {
        if (!gate.acquire(Use.PREPARATION)) return
        update { it.copy(preparing = true, error = null) }
        preparationJob = scope.launch {
            try {
                models.prepare { progress -> update { it.copy(preparation = progress.label,
                    progress = progress.fraction, modelsReady = progress.ready, error = progress.error) } }
            } catch (_: CancellationException) {
                update { it.copy(preparation = "Préparation annulée. Réessayer reprend les octets déjà téléchargés.") }
            } catch (_: Exception) {
                update { it.copy(error = it.error ?: "Préparation échouée. Vérifiez réseau et stockage, puis réessayez.") }
            } finally {
                gate.release(Use.PREPARATION)
                update { it.copy(preparing = false, modelsReady = models.isReady()) }
            }
        }
    }
    fun cancelPreparation() { preparationJob?.cancel() }
    fun reserveArm(): Boolean {
        if (!models.isReady() || !gate.acquire(Use.ARMED)) return false
        update { it.copy(phase = Phase.LOADING, error = null, message = "Chargement local des modèles, micro fermé.") }
        return true
    }
    fun armFailed() {
        gate.release(Use.ARMED)
        update { it.copy(phase = Phase.OFF, error = "Armement refusé. Revenez à cet écran visible et vérifiez les autorisations.") }
    }
    fun serviceEnded(interrupted: Boolean) {
        service = null
        gate.release(Use.ARMED)
        update { it.copy(phase = Phase.OFF, message = if (interrupted)
            "Service interrompu : texte reconnu conservé, son en attente perdu. Réarmez explicitement."
            else it.message + " Bulle désarmée.") }
    }
    fun clear() {
        if (state.value.phase != Phase.OFF || !gate.acquire(Use.RECOVERY)) return
        update { it.copy(recovering = true) }
        scope.launch(Dispatchers.IO) {
            try {
                journal.clear()
                update { it.copy(transcript = "", error = null, durationMs = 0, message = "Texte local effacé. Vous pouvez armer une nouvelle dictée.") }
            } catch (_: Exception) { update { it.copy(error = "Impossible d’effacer le texte local.") } }
            finally {
                gate.release(Use.RECOVERY)
                update { it.copy(recovering = false) }
            }
        }
    }
    fun remember(text: String): Boolean =
        runCatching { historyStore.add(text) }.onSuccess { items -> update { it.copy(history = items) } }.isSuccess
    /** Statistics are a rough indication: a failure here never affects the dictation itself. */
    fun count(text: String, durationMs: Long) {
        runCatching { statsStore.add(text, durationMs) }.onSuccess { weeks -> update { it.copy(stats = weeks) } }
    }
    fun clearStats() {
        runCatching { statsStore.clear() }.onSuccess { update { it.copy(stats = emptyList()) } }
    }
    fun saveVocabulary(text: String) {
        runCatching { vocabularyStore.write(text) }.onSuccess {
            val parsed = Vocabulary.parse(text)
            vocabulary = parsed
            update { it.copy(vocabulary = text.take(Vocabulary.MAX_TEXT_CHARS), error = null,
                message = "Mots enregistrés : ${parsed.replacements.size} remplacement(s), appliqué(s) à la prochaine dictée " +
                    "et à la prochaine transcription de réunion." +
                    (if (parsed.standaloneWords > 0) " ${parsed.standaloneWords} ligne(s) sans « => » : sans effet." else "")) }
        }.onFailure { update { state -> state.copy(error = "Impossible d’enregistrer la liste de mots.") } }
    }
    fun saveStopDelay(ms: Long) {
        val delay = StopDelay.clamp(ms)
        preferences.edit().putLong(STOP_DELAY, delay).apply()
        update { it.copy(stopDelayMs = delay) }
    }
    fun saveShowSubtitles(enabled: Boolean) {
        preferences.edit().putBoolean(SHOW_SUBTITLES, enabled).apply()
        update { it.copy(showSubtitles = enabled) }
    }
    fun clearHistory() {
        runCatching { historyStore.clear() }.onSuccess { update { it.copy(history = emptyList()) } }
    }
    fun copyText(text: String) {
        if (text.isEmpty()) return
        runCatching { PrivateClipboard(app).put(text) }.onSuccess {
            update { it.copy(message = "Texte copié comme contenu sensible. Collez-le vous-même.") }
        }.onFailure { update { state -> state.copy(error = "Copie refusée par Android.") } }
    }
    fun copy() {
        val text = state.value.transcript
        if (text.isEmpty()) return
        runCatching { PrivateClipboard(app).put(text) }.onSuccess {
            update { it.copy(message = "Texte copié comme contenu sensible. Collez-le vous-même et vérifiez les doublons. Dernier résultat : " +
                it.message.substringAfter("Dernier résultat : ").takeUnless { m -> m.startsWith("Texte copié") }.orEmpty()) }
        }.onFailure { update { state -> state.copy(error = "Copie refusée par Android. Transcription conservée ici.") } }
    }
    private companion object {
        const val STOP_DELAY = "stop_delay_ms"
        const val SHOW_SUBTITLES = "show_subtitles"
    }
}
