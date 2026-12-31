package be.arte.localdictate.insertion

import android.accessibilityservice.AccessibilityService
import android.content.ClipData
import android.content.ClipboardManager
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Before
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowAccessibilityService
import org.robolectric.shadows.ShadowClipboardManager
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Real service and framework nodes, fixture direct editor. No claim of phone InputConnection success. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [FocusedServiceShadow::class, ClipboardSpyShadow::class])
class InsertionServiceTest {
    private val dispatcher = StandardTestDispatcher()
    private lateinit var service: InsertionService
    private lateinit var node: AccessibilityNodeInfo
    private lateinit var clipboard: ClipboardManager
    private lateinit var editor: FixtureEditor
    @Before fun setup() {
        Dispatchers.setMain(dispatcher)
        service = Robolectric.buildService(InsertionService::class.java).create().get()
        ReflectionHelpers.callInstanceMethod<Void>(service, "onServiceConnected")
        clipboard = service.getSystemService(ClipboardManager::class.java)
        node = AccessibilityNodeInfo.obtain(View(service)).apply {
            packageName = "fixture.notes"
            className = "android.widget.EditText"
            viewIdResourceName = "fixture.notes:id/input"
            text = "abc def"
            isEditable = true; isFocused = true; isVisibleToUser = true; isEnabled = true
            setTextSelection(3, 3)
        }
        setWindow(7)
        shadowOf(node).setRefreshReturnValue(true)
        FocusedServiceShadow.focus = node
        FocusedServiceShadow.queries = 0
        editor = FixtureEditor()
        service.directEditor = DirectEditor { editor }
        service.startReadDispatcher = dispatcher
        clipboard.setPrimaryClip(ClipData.newPlainText("user", "À garder"))
        ClipboardSpyShadow.calls.clear()
        ClipboardSpyShadow.denyRead = false
    }
    @After fun cleanup() {
        service.onDestroy()
        FocusedServiceShadow.focus = null
        ClipboardSpyShadow.denyRead = false
        Dispatchers.resetMain()
    }
    private fun setWindow(id: Int) {
        val window = AccessibilityWindowInfo.obtain()
        shadowOf(window).setId(id)
        shadowOf(node).setAccessibilityWindowInfo(window)
    }
    private inner class FixtureEditor : DirectEditorSession {
        override var identity = EditorIdentity("fixture.notes", 123, "input", 1)
        var current = true
        var commitAllowed = true
        var context: EditorSurrounding? = EditorSurrounding("abc def", 3, 3, 0, false)
        var reads = 0
        var commits = 0
        var readEffect: (() -> Unit)? = null
        var commitEffect: ((String) -> Unit)? = null
        val sent = mutableListOf<String>()
        override fun isCurrent() = current
        override fun canCommit(context: EditorSurrounding) = current && commitAllowed
        override fun surrounding(): EditorSurrounding? { reads++; readEffect?.invoke(); return context }
        override fun commit(text: String) {
            commits++; sent += text
            val action = commitEffect
            if (action != null) action(text) else observe(text)
        }
        fun observe(text: String) {
            val start = node.textSelectionStart
            node.text = TargetPolicy.insertedText(node.text.toString(), start, node.textSelectionEnd, text)
            node.setTextSelection(start + text.length, start + text.length)
        }
    }
    private fun noClipboardOrNodeAction() {
        assertTrue("Automatic path touched clipboard: ${ClipboardSpyShadow.calls}", ClipboardSpyShadow.calls.isEmpty())
        assertTrue(shadowOf(node).performedActions.isEmpty())
    }
    @Test fun directCommitPreservesPrefixSuffixAndExactCollapsedCursorWithoutPasteAction() = runTest(dispatcher) {
        assertFalse(node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_PASTE })
        assertTrue(service.snapshot())
        assertTrue(service.insert(" Bonjour").contains("Insertion observée"))
        assertEquals("abc Bonjour def", node.text.toString())
        assertEquals(11, node.textSelectionStart)
        assertEquals(11, node.textSelectionEnd)
        assertEquals(1, editor.commits)
        noClipboardOrNodeAction()
        assertEquals("À garder", clipboard.primaryClip!!.getItemAt(0).text.toString())
    }
    @Test fun selectedTextIsNeverReplaced() = runTest(dispatcher) {
        assertTrue(service.snapshot())
        node.setTextSelection(3, 6)
        editor.context = EditorSurrounding(node.text.toString(), 3, 6, 0, false)
        assertTrue(service.insert("Hello").contains("rien n’est remplacé"))
        assertEquals(0, editor.commits); assertEquals("abc def", node.text.toString())
        noClipboardOrNodeAction()
    }
    @Test fun collapsedCursorAfterEmojiUsesUtf16() = runTest(dispatcher) {
        node.text = "😀 abc fin"
        node.setTextSelection(3, 3)
        editor.context = EditorSurrounding(node.text.toString(), 3, 3, 0, false)
        assertTrue(service.snapshot())
        assertTrue(service.insert("Hello🌍 ").contains("Insertion observée"))
        assertEquals("😀 Hello🌍 abc fin", node.text.toString())
        assertEquals(11, node.textSelectionEnd)
        noClipboardOrNodeAction()
    }
    @Test fun knownKeyboardCompositionAroundTheCursorIsKeptIntact() = runTest(dispatcher) {
        // Gboard composes "abc"; commitText replaces that region, so it is re-sent around the dictation.
        editor.context = EditorSurrounding("abc def", 3, 3, 0, false, composingStart = 0, composingEnd = 3)
        editor.commitEffect = { sent ->
            node.text = sent + node.text.toString().substring(3)
            node.setTextSelection(sent.length, sent.length)
        }
        assertTrue(service.snapshot())
        assertTrue(service.insert(" Bonjour").contains("Insertion observée"))
        assertEquals(listOf("abc Bonjour"), editor.sent)
        assertEquals("abc Bonjour def", node.text.toString())
        noClipboardOrNodeAction()
    }
    @Test fun compositionAwayFromTheCursorIsRefused() = runTest(dispatcher) {
        editor.context = EditorSurrounding("abc def", 3, 3, 0, false, composingStart = 4, composingEnd = 7)
        assertTrue(service.snapshot())
        assertTrue(service.insert("Bonjour").contains("hors du curseur"))
        assertEquals(0, editor.commits)
    }
    @Test fun unsupportedDirectEditorDoesNotFallBackToSupportedPaste() = runTest(dispatcher) {
        node.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_PASTE)
        service.directEditor = DirectEditor { null }
        assertFalse(service.snapshot())
        assertTrue(service.insert("bonjour").contains("refusée"))
        noClipboardOrNodeAction()
    }
    @Test fun unreadableClipboardDoesNotPreventDirectCommitAndIsNeverAccessed() = runTest(dispatcher) {
        ClipboardSpyShadow.denyRead = true
        assertTrue(service.snapshot())
        assertTrue(service.insert(" Bonjour").contains("Insertion observée"))
        noClipboardOrNodeAction()
    }
    @Test fun emptyFieldShowingItsHintReceivesTheText() = runTest(dispatcher) {
        // Android reports the hint as the text of an empty TextView; the editor sees an empty field.
        node.text = "Envoyer un message"; node.isShowingHintText = true; node.setTextSelection(0, 0)
        editor.context = EditorSurrounding("", 0, 0, 0, false)
        editor.commitEffect = { text ->
            node.isShowingHintText = false; node.text = text; node.setTextSelection(text.length, text.length)
        }
        assertTrue(service.snapshot())
        assertTrue(service.insert("Bonjour").contains("Insertion observée"))
        assertEquals(listOf("Bonjour"), editor.sent)
        noClipboardOrNodeAction()
    }
    @Test fun emptyEditableFieldWithoutReportedCursorReceivesTheText() = runTest(dispatcher) {
        // TextView reports a selection only for non-empty text: an empty composer has no cursor in accessibility.
        node.text = "Envoyer un message"; node.isShowingHintText = true; node.setTextSelection(-1, -1)
        editor.context = EditorSurrounding("", 0, 0, 0, false)
        editor.commitEffect = { text ->
            node.isShowingHintText = false; node.text = text; node.setTextSelection(text.length, text.length)
        }
        assertTrue(service.snapshot())
        assertTrue(service.insert("Bonjour").contains("Insertion observée"))
        assertEquals(listOf("Bonjour"), editor.sent)
        noClipboardOrNodeAction()
    }
    @Test fun nonEmptyEditableFieldWithoutReportedCursorIsStillRefused() = runTest(dispatcher) {
        node.setTextSelection(-1, -1)
        assertFalse(service.snapshot())
        assertTrue(service.lastRefusal.contains("non éligible"))
        assertEquals(0, editor.commits); noClipboardOrNodeAction()
    }
    /** Web or custom view: focused, not exposed as editable, no selection; the keyboard's editor holds the field. */
    private fun editorOnlyField(fieldText: String = "Salut", cursor: Int = fieldText.length) {
        node.isEditable = false; node.text = "Conversation avec Marie, 3 messages non lus"; node.setTextSelection(-1, -1)
        node.className = "android.webkit.WebView"
        editor.context = EditorSurrounding(fieldText, cursor, cursor, 0, false)
        editor.commitEffect = { sent ->
            val now = checkNotNull(editor.context)
            val text = TargetPolicy.insertedText(now.text, now.start, now.end, sent)
            editor.context = EditorSurrounding(text, now.start + sent.length, now.start + sent.length, 0, false)
        }
    }
    @Test fun nonEditableFocusedFieldReceivesTheTextThroughTheKeyboardEditor() = runTest(dispatcher) {
        editorOnlyField()
        assertTrue(service.snapshot())
        assertTrue(service.insert(" Bonjour").contains("Insertion observée"))
        assertEquals(listOf(" Bonjour"), editor.sent)
        assertEquals("Salut Bonjour", editor.context!!.text)
        noClipboardOrNodeAction()
    }
    @Test fun editorOnlyFieldChangedDuringTheDictationIsRefused() = runTest(dispatcher) {
        editorOnlyField()
        assertTrue(service.snapshot()); advanceUntilIdle()
        editor.context = EditorSurrounding("Salut toi", 9, 9, 0, false)
        assertTrue(service.insert(" Bonjour").contains("modifié pendant la dictée"))
        assertEquals(0, editor.commits); noClipboardOrNodeAction()
    }
    @Test fun editorOnlyCursorMovedOrSelectionIsRefused() = runTest(dispatcher) {
        for (moved in listOf(EditorSurrounding("Salut", 2, 2, 0, false), EditorSurrounding("Salut", 0, 5, 0, false))) {
            editorOnlyField()
            assertTrue(service.snapshot()); advanceUntilIdle()
            editor.context = moved
            assertTrue(service.insert("Bonjour").startsWith("Insertion refusée"))
            assertEquals(0, editor.commits)
        }
    }
    @Test fun editorOnlyAnotherFieldOrNodeIsRefused() = runTest(dispatcher) {
        editorOnlyField()
        assertTrue(service.snapshot()); advanceUntilIdle()
        editor.identity = EditorIdentity("fixture.notes", 123, "search", 1)
        assertTrue(service.insert("Bonjour").contains("autre champ de saisie"))
        editorOnlyField(); editor.identity = EditorIdentity("fixture.notes", 123, "input", 1)
        assertTrue(service.snapshot()); advanceUntilIdle()
        setWindow(8)
        assertTrue(service.insert("Bonjour").contains("autre champ ou autre application"))
        assertEquals(0, editor.commits)
    }
    @Test fun nonEditableInputFocusViewWithFocusFalseReceivesTextThroughKeyboardEditor() = runTest(dispatcher) {
        // Custom/Compose/Web views (e.g. Hermes) may hold FOCUS_INPUT while reporting isFocused=false.
        editorOnlyField(fieldText = "", cursor = 0)
        node.text = ""; node.className = "android.view.View"; node.isFocused = false
        assertTrue(service.snapshot())
        assertTrue(service.insert("Bonjour").contains("Insertion observée"))
        assertEquals(listOf("Bonjour"), editor.sent)
        assertEquals("Bonjour", editor.context!!.text)
        noClipboardOrNodeAction()
    }
    @Test fun editorOnlyUnknownOffsetMinusOneIsAcceptedWhenPositivelyUntruncatedAndConfirmed() = runTest(dispatcher) {
        // Default InputConnection.getSurroundingText fallback reports offset=-1 when absolute offset is unknown.
        node.isEditable = false; node.text = ""; node.setTextSelection(-1, -1)
        node.className = "android.view.View"; node.isFocused = false
        editor.context = EditorSurrounding("", 0, 0, -1, false)
        editor.commitEffect = { sent ->
            val now = checkNotNull(editor.context)
            val text = TargetPolicy.insertedText(now.text, now.start, now.end, sent)
            editor.context = EditorSurrounding(text, now.start + sent.length, now.start + sent.length, -1, false)
        }
        assertTrue(service.snapshot())
        assertTrue(service.insert("Bonjour").contains("Insertion observée"))
        assertEquals(listOf("Bonjour"), editor.sent)
        assertEquals("Bonjour", editor.context!!.text)
        noClipboardOrNodeAction()
    }
    @Test fun editorOnlyPositiveOffsetOrUnknownCursorIsRefused() = runTest(dispatcher) {
        editorOnlyField(fieldText = "Salut", cursor = 5)
        editor.context = EditorSurrounding("Salut", 5, 5, 1, false)
        assertTrue(service.snapshot()); advanceUntilIdle()
        assertTrue(service.insert("Bonjour").contains("contexte tronqué"))
        assertEquals(0, editor.commits)

        editorOnlyField(fieldText = "", cursor = 0)
        editor.context = EditorSurrounding("", -1, -1, -1, false)
        assertTrue(service.snapshot()); advanceUntilIdle()
        assertTrue(service.insert("Bonjour").contains("curseur inconnu"))
        assertEquals(0, editor.commits)
    }
    @Test fun editorOnlyPasswordHiddenDisabledOrForeignEditorIsNotTargeted() {
        for (setup in listOf<() -> Unit>({ node.isPassword = true }, { node.isVisibleToUser = false },
            { node.isEnabled = false }, { editor.identity = EditorIdentity("other.app", 1, "input", 1) })) {
            editorOnlyField(); editor.identity = EditorIdentity("fixture.notes", 123, "input", 1)
            node.isPassword = false; node.isVisibleToUser = true; node.isEnabled = true; node.isFocused = true
            setup()
            assertFalse(service.snapshot())
        }
        editorOnlyField(); editor.identity = EditorIdentity("fixture.notes", 123, "input", 1)
        service.directEditor = DirectEditor { null }
        assertFalse(service.snapshot())
        assertTrue(service.lastRefusal.contains("aucun éditeur"))
    }
    @Test fun editorOnlyUnreadableStartIsRefused() = runTest(dispatcher) {
        editorOnlyField(); editor.context = null
        assertTrue(service.snapshot()); advanceUntilIdle()
        editor.context = EditorSurrounding("Salut", 5, 5, 0, false)
        assertTrue(service.insert("Bonjour").contains("illisible au démarrage"))
        assertEquals(0, editor.commits)
    }
    @Test fun fieldEditedDuringDictationGetsTheTextAtItsCurrentCursor() = runTest(dispatcher) {
        assertTrue(service.snapshot())
        node.text = "abc defgh"; node.setTextSelection(9, 9)
        editor.context = EditorSurrounding("abc defgh", 9, 9, 0, false)
        assertTrue(service.insert(" Bonjour").contains("Insertion observée"))
        assertEquals("abc defgh Bonjour", node.text.toString())
    }
    @Test fun fieldAndEditorDisagreeingBlocks() = runTest(dispatcher) {
        assertTrue(service.snapshot()); node.text = "changed"
        assertTrue(service.insert("Bonjour").contains("insertion annulée")); assertEquals(0, editor.commits)
        noClipboardOrNodeAction()
    }
    @Test fun changedSelectionBlocks() = runTest(dispatcher) {
        assertTrue(service.snapshot()); node.setTextSelection(0, 0)
        service.insert("Bonjour"); assertEquals(0, editor.commits); noClipboardOrNodeAction()
    }
    @Test fun inputRestartedOnTheSameFieldUsesTheFreshEditor() = runTest(dispatcher) {
        assertTrue(service.snapshot())
        editor.current = false // The keyboard or the app restarted input during the dictation.
        val fresh = FixtureEditor()
        service.directEditor = DirectEditor { fresh }
        assertTrue(service.insert(" Bonjour").contains("Insertion observée"))
        assertEquals(0, editor.commits); assertEquals(1, fresh.commits)
    }
    @Test fun replacedFocusedNodeWithSameValuesIsNotTheOriginalTarget() = runTest(dispatcher) {
        assertTrue(service.snapshot())
        FocusedServiceShadow.focus = AccessibilityNodeInfo.obtain(View(service)).apply {
            packageName = node.packageName; text = node.text; className = node.className
            viewIdResourceName = node.viewIdResourceName
            isEditable = true; isFocused = true; isVisibleToUser = true; isEnabled = true
            setTextSelection(3, 3)
        }
        service.insert("Bonjour"); assertEquals(0, editor.commits)
    }
    @Test fun windowDriftBlocks() = runTest(dispatcher) {
        assertTrue(service.snapshot()); setWindow(8)
        service.insert("Bonjour"); assertEquals(0, editor.commits)
    }
    @Test fun passwordVisibilityEnabledAndEditableDriftBlock() = runTest(dispatcher) {
        for (drift in listOf<() -> Unit>({ node.isPassword = true }, { node.isVisibleToUser = false },
            { node.isEnabled = false }, { node.isEditable = false }, { node.isFocused = false },
            { node.inputType = 129 }, { node.packageName = "other.app" })) {
            node.isPassword = false; node.isVisibleToUser = true; node.isEnabled = true
            node.isEditable = true; node.isFocused = true; node.inputType = 1; node.packageName = "fixture.notes"
            assertTrue(service.snapshot()); drift()
            service.insert("Bonjour"); assertEquals(0, editor.commits)
        }
        noClipboardOrNodeAction()
    }
    @Test fun passwordOwnAppAndEditorPasswordCannotBeSnapshotted() {
        node.isPassword = true; assertFalse(service.snapshot())
        node.isPassword = false; node.inputType = 225; assertFalse(service.snapshot())
        node.inputType = 1; node.packageName = service.packageName; assertFalse(service.snapshot())
        node.packageName = "fixture.notes"; editor.identity = editor.identity.copy(inputType = 129)
        assertFalse(service.snapshot())
    }
    @Test fun unavailableTruncatedOffsetSelectionAndTextMismatchAreRejected() = runTest(dispatcher) {
        val good = editor.context!!
        for (context in listOf(null, good.copy(text = "abc"), good.copy(offset = 1), good.copy(start = 2),
            good.copy(end = 4), good.copy(text = "xyz def"), good.copy(composing = true))) {
            editor.context = context
            assertTrue(service.snapshot())
            assertTrue(service.insert("Bonjour").contains("insertion annulée"))
        }
        assertEquals(0, editor.commits); noClipboardOrNodeAction()
    }
    @Test fun oversizedFieldIsNotReadAndNeverCommitted() {
        node.text = "a".repeat(32_769)
        assertFalse(service.snapshot()); assertEquals(0, editor.reads)
    }
    @Test fun contextReadDriftIsRevalidatedAfterOffMainRead() = runTest(dispatcher) {
        assertTrue(service.snapshot())
        editor.readEffect = { node.setTextSelection(0, 0) }
        service.insert("Bonjour"); assertEquals(0, editor.commits)
    }
    @Test fun composingRangeAppearingAfterContextReadBlocksBeforeSingleCommit() = runTest(dispatcher) {
        assertTrue(service.snapshot()); editor.readEffect = { editor.commitAllowed = false }
        service.insert("Bonjour"); assertEquals(0, editor.commits)
        noClipboardOrNodeAction()
    }
    @Test fun exceptionAfterVoidCommitIsUncertainAndNeverRetried() = runTest(dispatcher) {
        assertTrue(service.snapshot()); editor.commitEffect = { error("Fixture remote disconnect") }
        assertTrue(service.insert("Bonjour").contains("non confirmée"))
        service.insert("Bonjour"); assertEquals(1, editor.commits)
        noClipboardOrNodeAction()
    }
    @Test fun editorRebindDuringContextReadBlocks() = runTest(dispatcher) {
        assertTrue(service.snapshot()); editor.readEffect = { editor.current = false }
        service.insert("Bonjour"); assertEquals(0, editor.commits)
    }
    @Test fun acceptedButUnobservedOrWrongCursorCommitRemainsUncertain() = runTest(dispatcher) {
        assertTrue(service.snapshot()); editor.commitEffect = {}
        assertTrue(service.insert("Bonjour").contains("non confirmée"))
        node.text = "abc def"; node.setTextSelection(3, 3)
        assertTrue(service.snapshot())
        editor.commitEffect = { editor.observe(it); node.setTextSelection(0, 0) }
        assertTrue(service.insert("Bonjour").contains("non confirmée"))
        assertEquals(2, editor.commits); noClipboardOrNodeAction()
    }
    @Test fun windowEventDuringVerificationDoesNotHideAFreshMatchingRead() = runTest(dispatcher) {
        assertTrue(service.snapshot())
        editor.commitEffect = {
            editor.observe(it)
            service.onAccessibilityEvent(AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED))
        }
        assertTrue(service.insert("Bonjour").contains("Insertion observée"))
        assertEquals(1, editor.commits)
    }
    @Test fun focusEventDuringVerificationDoesNotHideAFreshMatchingRead() = runTest(dispatcher) {
        assertTrue(service.snapshot())
        editor.commitEffect = {
            editor.observe(it)
            service.onAccessibilityEvent(AccessibilityEvent.obtain(AccessibilityEvent.TYPE_VIEW_FOCUSED))
        }
        assertTrue(service.insert("Bonjour").contains("Insertion observée"))
    }
    @Test fun doubleInvocationDuringReadOrVerificationCommitsOnceAndNeverRetries() = runTest(dispatcher) {
        assertTrue(service.snapshot())
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        editor.readEffect = { entered.countDown(); check(release.await(3, TimeUnit.SECONDS)) }
        val first = async { service.insert("Bonjour") }
        assertTrue(withContext(Dispatchers.IO) { entered.await(3, TimeUnit.SECONDS) })
        assertTrue(service.insert("Bonjour").contains("déjà en cours"))
        release.countDown()
        while (editor.commits == 0) { runCurrent(); delay(10) }
        assertTrue(service.insert("Bonjour").contains("déjà en cours"))
        assertTrue(first.await().contains("Insertion observée"))
        service.insert("Bonjour")
        assertEquals(1, editor.commits); noClipboardOrNodeAction()
    }
    @Test fun eventsAloneNeverQueryOrHarvestWindows() {
        repeat(20) { service.onAccessibilityEvent(AccessibilityEvent.obtain(AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED)) }
        assertEquals(0, FocusedServiceShadow.queries)
    }
    @Test fun missingAccessibilityKeepsTextWithoutCommit() = runTest(dispatcher) {
        assertTrue(service.snapshot()); service.onUnbind(null)
        assertTrue(service.insert("Bonjour").contains("refusée")); assertEquals(0, editor.commits)
    }
    @Test fun systemUiWindowEventsDoNotCancelAnUnchangedTarget() = runTest(dispatcher) {
        assertTrue(service.snapshot())
        service.onAccessibilityEvent(AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
            .apply { packageName = "com.android.systemui" })
        assertTrue(service.insert("Bonjour").contains("Insertion observée"))
    }
    @Test fun eventsNeverDecideAloneTheFreshFieldDoes() = runTest(dispatcher) {
        // Phones emit focus/window events from the target app itself during a dictation (Keep, Gboard).
        assertTrue(service.snapshot())
        for (type in listOf(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, AccessibilityEvent.TYPE_VIEW_FOCUSED))
            service.onAccessibilityEvent(AccessibilityEvent.obtain(type).apply { packageName = "fixture.notes" })
        assertTrue(service.insert("Bonjour").contains("Insertion observée"))
    }
    @Test fun genericWindowsChangedEventsAloneDoNotCancelAnUnchangedTarget() = runTest(dispatcher) {
        // Keyboard and overlay windows change during a long dictation; the field itself is re-verified.
        assertTrue(service.snapshot())
        service.onAccessibilityEvent(AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOWS_CHANGED))
        assertTrue(service.insert("Bonjour").contains("Insertion observée"))
        assertEquals(1, editor.commits)
    }
}

@Implements(AccessibilityService::class)
class FocusedServiceShadow : ShadowAccessibilityService() {
    @Implementation fun findFocus(focusType: Int): AccessibilityNodeInfo? { queries++; return focus }
    @Implementation fun getRootInActiveWindow(): AccessibilityNodeInfo? = error("Active root may be the overlay; must not be queried")
    companion object { var focus: AccessibilityNodeInfo? = null; var queries = 0 }
}
@Implements(ClipboardManager::class)
class ClipboardSpyShadow : ShadowClipboardManager() {
    @Implementation override fun getPrimaryClip(): ClipData? { calls += "read"; return if (denyRead) null else super.getPrimaryClip() }
    @Implementation override fun setPrimaryClip(clip: ClipData) { calls += "write"; super.setPrimaryClip(clip) }
    @Implementation override fun clearPrimaryClip() { calls += "clear"; super.clearPrimaryClip() }
    companion object { val calls = mutableListOf<String>(); var denyRead = false }
}
