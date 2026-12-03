package be.arte.localdictate

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import be.arte.localdictate.session.Phase
import be.arte.localdictate.session.WeekStats
import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MainActivityTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val controller get() = (compose.activity.application as DictateApplication).controller
    @Before fun cleanState() {
        compose.runOnIdle {
            controller.journal.clear()
            controller.update { it.copy(transcript = "", error = null, phase = Phase.OFF, preparing = false, diagnostic = null) }
        }
    }
    @Test fun launchHasNoAutomaticDownloadMicrophoneOrService() {
        compose.onNodeWithText("LocalDictate").assertIsDisplayed()
        compose.onNodeWithText("Jusqu’à 15 minutes").assertIsDisplayed()
        compose.onNodeWithTag("arm").performScrollTo().assertIsNotEnabled()
        compose.runOnIdle {
            assertNull(shadowOf(compose.activity).nextStartedService)
            assertFalse(controller.state.value.preparing)
            assertEquals(Phase.OFF, controller.state.value.phase)
            assertEquals(PackageManager.PERMISSION_DENIED, compose.activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO))
            assertFalse(java.io.File(compose.activity.filesDir, "models/downloads").exists())
        }
    }
    @Test fun vocabularyIsSavedPrivatelyAndParsedForTheNextDictation() {
        compose.runOnIdle { controller.saveVocabulary("") }
        compose.onNodeWithTag("vocabulary-save").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("vocabulary").performScrollTo().performTextInput("Parakeet\npara kit => Parakeet")
        compose.onNodeWithTag("vocabulary-save").performScrollTo().assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals("Parakeet\npara kit => Parakeet",
                java.io.File(compose.activity.filesDir, "dictation/vocabulary.txt").readText())
            assertEquals(listOf("Parakeet"), controller.vocabulary.hotwords)
            assertEquals("le modèle Parakeet", controller.vocabulary.apply("le modèle para kit"))
            assertTrue(controller.state.value.message.startsWith("Mots enregistrés : 1 remplacement(s), appliqué(s)"))
        }
        compose.onNodeWithTag("vocabulary-save").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("mode-meeting").performScrollTo().performClick()
        compose.onNodeWithTag("vocabulary").assertDoesNotExist()
        compose.runOnIdle { controller.saveVocabulary("") }
    }
    @Test fun stopDelayDefaultsToHalfASecondAndIsSavedPrivately() {
        compose.runOnIdle {
            compose.activity.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE).edit().clear().commit()
            controller.saveStopDelay(be.arte.localdictate.session.StopDelay.DEFAULT_MS)
        }
        compose.onNodeWithTag("stop-delay-label").performScrollTo().assertTextEquals("Délai avant l’arrêt du micro : 0,5 s")
        compose.onNodeWithTag("stop-delay").performScrollTo()
            .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.SetProgress) { it(1_200f) }
        compose.onNodeWithTag("stop-delay-label").assertTextEquals("Délai avant l’arrêt du micro : 1,2 s")
        compose.runOnIdle {
            assertEquals(1_200L, controller.state.value.stopDelayMs)
            assertEquals(1_200L, compose.activity.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE)
                .getLong("stop_delay_ms", -1))
        }
        compose.onNodeWithTag("mode-meeting").performScrollTo().performClick()
        compose.onNodeWithTag("stop-delay").assertDoesNotExist()
        compose.runOnIdle { controller.saveStopDelay(be.arte.localdictate.session.StopDelay.DEFAULT_MS) }
    }
    @Test fun showSubtitlesDefaultsToTrueAndIsSavedPrivately() {
        compose.runOnIdle {
            compose.activity.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE).edit().clear().commit()
            controller.saveShowSubtitles(true)
        }
        compose.onNodeWithTag("show-subtitles").performScrollTo().assertIsOn().performClick()
        compose.onNodeWithTag("show-subtitles").assertIsOff()
        compose.runOnIdle {
            assertFalse(controller.state.value.showSubtitles)
            assertFalse(compose.activity.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE)
                .getBoolean("show_subtitles", true))
        }
        compose.onNodeWithTag("mode-meeting").performScrollTo().performClick()
        compose.onNodeWithTag("show-subtitles").assertDoesNotExist()
        compose.runOnIdle { controller.saveShowSubtitles(true) }
    }
    @Test fun dictationDiagnosticIsShownOnlyWhenPresent() {
        compose.onNodeWithTag("session-diagnostic").assertDoesNotExist()
        val line = "Diagnostic : micro 180 ms après le toucher • crête −31 dBFS • gain ×6,2 • 0 segment, 0,0 s"
        compose.runOnIdle { controller.update { it.copy(diagnostic = line) } }
        compose.onNodeWithTag("session-diagnostic").performScrollTo().assertTextEquals(line)
        compose.runOnIdle { controller.update { it.copy(diagnostic = null) } }
        compose.onNodeWithTag("session-diagnostic").assertDoesNotExist()
    }
    @Test fun savedMeetingShowsFrenchPhaseAndReadableDuration() {
        val meetings = (compose.activity.application as DictateApplication).meetings
        val session = meetings.repository.create()
            .copy(phase = be.arte.localdictate.meeting.MeetingPhase.RECORDED, durationMs = 3_784_000)
        meetings.repository.save(session)
        kotlinx.coroutines.runBlocking { meetings.refresh() }
        compose.onNodeWithTag("mode-meeting").performClick()
        compose.onNodeWithText("Durée : 1 h 03 min • État : audio sauvegardé, prêt pour traitement").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("RECORDED", substring = true).assertDoesNotExist()
        compose.runOnIdle { meetings.repository.delete(session.id) }
    }
    @Test fun meetingIsHonestAndNeverStartsAService() {
        compose.onNodeWithTag("mode-meeting").performClick()
        compose.onNodeWithText("Jusqu’à 2 heures").assertIsDisplayed()
        compose.onNodeWithTag("meeting-start").assertIsDisplayed()
        compose.onNodeWithText("Aucun collage automatique", substring = true).assertIsDisplayed()
        compose.onNodeWithTag("arm").assertDoesNotExist()
        compose.runOnIdle { assertNull(shadowOf(compose.activity).nextStartedService) }
    }
    @Test fun meetingGainIsSavedPrivatelyAndShownOnlyInMeetingMode() {
        val meetings = (compose.activity.application as DictateApplication).meetings
        compose.runOnIdle { meetings.saveGain(0) }
        compose.onNodeWithTag("meeting-gain-12").assertDoesNotExist()
        compose.onNodeWithTag("mode-meeting").performClick()
        compose.onNodeWithTag("meeting-gain-label").performScrollTo().assertTextEquals("Gain automatique à la transcription : aucun")
        compose.onNodeWithTag("meeting-gain-0").assertIsSelected()
        compose.onNodeWithTag("meeting-gain-12").performScrollTo().performClick()
        compose.onNodeWithTag("meeting-gain-label").assertTextEquals("Gain automatique à la transcription : +12 dB")
        compose.onNodeWithTag("meeting-gain-12").assertIsSelected()
        compose.runOnIdle {
            assertEquals(12, meetings.state.value.gainDb)
            assertEquals(12, compose.activity.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE)
                .getInt("meeting_gain_db", -1))
            assertNull(shadowOf(compose.activity).nextStartedService)
            meetings.saveGain(0)
        }
    }
    @Test fun chainingRecordingsIsOffByDefaultAndSavedPrivately() {
        val meetings = (compose.activity.application as DictateApplication).meetings
        compose.runOnIdle { assertFalse(meetings.state.value.chainRecordings) }
        compose.onNodeWithTag("mode-meeting").performClick()
        compose.onNodeWithTag("meeting-chain").performScrollTo().assertIsOff().performClick()
        compose.onNodeWithTag("meeting-chain").assertIsOn()
        compose.runOnIdle {
            assertTrue(meetings.state.value.chainRecordings)
            assertTrue(compose.activity.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE)
                .getBoolean("meeting_chain_recordings", false))
            assertNull(shadowOf(compose.activity).nextStartedService)
            meetings.saveChain(false)
        }
    }
    @Test fun recordingMeetingShowsLiveLevelAndStopsWithoutTranscribing() {
        val meetings = (compose.activity.application as DictateApplication).meetings
        compose.runOnIdle {
            meetings.update { it.copy(busy = true, phase = be.arte.localdictate.meeting.MeetingPhase.RECORDING, durationMs = 5_000) }
            meetings.pushLevel(0.1f)
        }
        compose.onNodeWithTag("mode-meeting").performClick()
        compose.onNodeWithTag("meeting-level").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("meeting-stop").assertTextEquals("Arrêter l’enregistrement")
        compose.onNodeWithTag("meeting-gain-label").assertDoesNotExist()
        compose.runOnIdle {
            meetings.update { it.copy(busy = false, phase = null, durationMs = 0) }
            meetings.resetLevels()
        }
    }
    @Test fun selectedModeIsHighlighted() {
        compose.onNodeWithTag("mode-dictation").assertIsSelected()
        compose.onNodeWithTag("mode-meeting").assertIsNotSelected()
        compose.onNodeWithTag("mode-meeting").performClick()
        compose.onNodeWithTag("mode-meeting").assertIsSelected()
        compose.onNodeWithTag("mode-dictation").assertIsNotSelected()
    }
    @Test fun eachSavedMeetingCanBeDeletedAfterConfirmation() {
        val meetings = (compose.activity.application as DictateApplication).meetings
        val session = meetings.repository.create()
            .copy(phase = be.arte.localdictate.meeting.MeetingPhase.RECORDED)
        meetings.repository.save(session)
        kotlinx.coroutines.runBlocking { meetings.refresh() }
        compose.onNodeWithTag("mode-meeting").performClick()
        compose.onNodeWithTag("meeting-delete-${session.id}").performScrollTo().performClick()
        compose.onNodeWithText("Annuler").performClick()
        compose.runOnIdle { assertTrue(meetings.repository.directory(session.id).exists()) }
        compose.onNodeWithTag("meeting-delete-${session.id}").performScrollTo().performClick()
        compose.onNodeWithTag("meeting-delete-confirm").performClick()
        compose.waitUntil(5_000) { !java.io.File(meetings.repository.root, session.id).exists() }
        compose.waitUntil(5_000) { meetings.state.value.sessions.none { it.id == session.id } }
        compose.onNodeWithTag("meeting-delete-${session.id}").assertDoesNotExist()
    }
    @Test fun selectedModeSurvivesRecreationWithoutArming() {
        compose.onNodeWithTag("mode-meeting").performClick()
        compose.activityRule.scenario.recreate()
        compose.onNodeWithText("Jusqu’à 2 heures").assertIsDisplayed()
        compose.runOnIdle { assertNull(shadowOf(compose.activity).nextStartedService) }
    }
    @Test fun accessibilityExplainsBroadPermissionBeforeOpeningSettings() {
        compose.onNodeWithTag("setup-accessibility").performScrollTo().performClick()
        compose.onNodeWithText("Android autorise un accès large", substring = true).assertIsDisplayed()
        compose.onNodeWithTag("accessibility-settings").performClick()
        compose.runOnIdle {
            assertEquals(Settings.ACTION_ACCESSIBILITY_SETTINGS, shadowOf(compose.activity).nextStartedActivity.action)
            assertNull(shadowOf(compose.activity).nextStartedService)
        }
    }
    @Test fun overlayLinkTargetsThisAppAndDoesNotArmOnReturn() {
        compose.onNodeWithTag("setup-overlay").performScrollTo().performClick()
        compose.runOnIdle {
            val intent = shadowOf(compose.activity).nextStartedActivity
            assertEquals(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, intent.action)
            assertEquals("package:${compose.activity.packageName}", intent.data.toString())
        }
        compose.activityRule.scenario.recreate()
        compose.runOnIdle { assertNull(shadowOf(compose.activity).nextStartedService) }
        compose.onNodeWithTag("arm").performScrollTo().assertIsNotEnabled()
    }
    @Test fun microphoneRequestIsUserDrivenAndPermissionReturnCannotStartCapture() {
        compose.onNodeWithTag("setup-microphone").performScrollTo().performClick()
        compose.runOnIdle {
            assertArrayEquals(arrayOf(Manifest.permission.RECORD_AUDIO), shadowOf(compose.activity).lastRequestedPermission.requestedPermissions)
            shadowOf(compose.activity.application).grantPermissions(Manifest.permission.RECORD_AUDIO)
        }
        compose.activityRule.scenario.recreate()
        compose.runOnIdle {
            assertEquals(Phase.OFF, controller.state.value.phase)
            assertNull(shadowOf(compose.activity).nextStartedService)
        }
        compose.onNodeWithTag("arm").performScrollTo().assertIsNotEnabled()
    }
    @Test fun recoveryIsVisibleAndRecreationDoesNotDuplicateInsertion() {
        compose.runOnIdle {
            val id = controller.journal.begin().id
            val recovered = controller.journal.append(id, "Texte récupéré FR/EN")
            controller.update { it.copy(transcript = recovered.text,
                message = "Dictée interrompue : copie manuelle disponible.") }
        }
        compose.activityRule.scenario.recreate()
        compose.onNodeWithTag("transcript").performScrollTo().assertTextEquals("Texte récupéré FR/EN")
        compose.onNodeWithTag("copy").assertIsEnabled()
        compose.runOnIdle {
            assertNull(shadowOf(compose.activity).nextStartedService)
            assertFalse(controller.journal.read().insertionAttempted)
            val vm = ViewModelProvider(compose.activity,
                DictationViewModel.Factory(compose.activity.application))[DictationViewModel::class.java]
            assertSame(controller, vm.controller)
        }
    }
    @Test fun missingPermissionsAndProcessingGateRecordingAndPreparation() {
        compose.runOnIdle { controller.update { it.copy(phase = Phase.PROCESSING) } }
        compose.onNodeWithTag("prepare").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("arm").assertDoesNotExist()
        compose.onNodeWithTag("stop").assertDoesNotExist()
        compose.onNodeWithTag("disarm").performScrollTo().assertIsEnabled()
    }
    @Test fun weeklyStatsAreShownAndCanBeCleared() {
        compose.runOnIdle {
            controller.statsStore.clear()
            controller.update { it.copy(stats = emptyList()) }
            controller.count("Bonjour tout le monde", 90_000)
        }
        compose.onNodeWithText("Statistiques par semaine").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("stats-0").assertTextContains("4 mots • 1 min • 1 dictée", substring = true)
        compose.onNodeWithTag("stats-clear").performScrollTo().performClick()
        compose.onNodeWithTag("stats-0").assertDoesNotExist()
        compose.runOnIdle { assertTrue(controller.statsStore.read().isEmpty()) }
    }
    @Test fun weekLineFormatsLongTotals() {
        assertEquals("Semaine du 26 oct. : 12\u202f345 mots • 2 h 05 • 31 dictées",
            weekLine(WeekStats(LocalDate.of(2026, 10, 26), 12_345, 125 * 60_000L, 31)))
    }
}
