package be.arte.localdictate.insertion

import org.junit.Assert.*
import org.junit.Test

class TargetPolicyTest {
    private val own = "be.arte.localdictate"
    private val target = TargetState("notes", 7, "field", "EditText", TargetPolicy.hash("abc def"),
        7, 3, 3, true, false, true)
    @Test fun insertionAtCursorPreservesBothSides() {
        assertEquals("abc Bonjour def", TargetPolicy.insertedText("abc def", 3, 3, " Bonjour"))
        assertTrue(TargetPolicy.unchanged(target, target.copy(), own))
    }
    @Test fun onlyOriginalSelectionMayBeReplaced() {
        assertEquals("abc Hello", TargetPolicy.insertedText("abc def", 4, 7, "Hello"))
        assertFalse(TargetPolicy.unchanged(target, target.copy(end = 7), own))
    }
    @Test fun passwordOwnAppAndUnsupportedTargetsAreRejected() {
        listOf(target.copy(password = true), target.copy(packageName = own), target.copy(editable = false),
            target.copy(visible = false), target.copy(enabled = false), target.copy(focused = false), target.copy(start = -1),
            target.copy(end = 8), target.copy(start = 5, end = 3)).forEach {
            assertFalse(TargetPolicy.eligible(it, own))
        }
    }
    @Test fun editorOnlyAllowsUnfocusedInputFocusNodeAndRejectsHiddenDisabledPasswordOwnApp() {
        val view = target.copy(editable = false, focused = false, start = 0, end = 0, length = 0, className = "android.view.View")
        assertTrue(TargetPolicy.editorOnlyEligible(view, own))
        listOf(view.copy(password = true), view.copy(packageName = own), view.copy(packageName = ""),
            view.copy(visible = false), view.copy(enabled = false)).forEach {
            assertFalse(TargetPolicy.editorOnlyEligible(it, own))
        }
    }
    @Test fun changedAppWindowFieldContentOrCursorNeverPassesRevalidation() {
        listOf(target.copy(packageName = "browser"), target.copy(windowId = 8), target.copy(viewId = "other"),
            target.copy(className = "OtherEdit"), target.copy(contentHash = TargetPolicy.hash("modified")),
            target.copy(length = 8), target.copy(start = 4, end = 4)).forEach {
            assertFalse(TargetPolicy.unchanged(target, it, own))
        }
    }
    @Test fun directContextMustMatchTheEditorPackageTypeAndKnownViewId() {
        val context = EditorSurrounding("abc def", 3, 3, 0, false)
        val identity = EditorIdentity("notes", 7, "field", 1, "field")
        assertTrue(DirectContextPolicy.matches(target.copy(inputType = 1), identity, context))
        assertTrue(DirectContextPolicy.matches(target.copy(inputType = 1), identity, context.copy(offset = -1)))
        for (changed in listOf(identity.copy(packageName = "other"), identity.copy(inputType = 2),
            identity.copy(viewId = "other"), identity.copy(inputType = 129))) {
            assertFalse(DirectContextPolicy.matches(target.copy(inputType = 1), changed, context))
        }
        assertNull(DirectContextPolicy.changedSince(EditorStart.of(context.copy(offset = -1)), context.copy(offset = -1)))
        assertNotNull(DirectContextPolicy.changedSince(EditorStart.of(context.copy(offset = 1)), context.copy(offset = 1)))
        assertNotNull(DirectContextPolicy.changedSince(
            EditorStart.of(context.copy(offset = -1)),
            EditorSurrounding("a".repeat(DirectContextPolicy.MAX_FIELD_LENGTH), DirectContextPolicy.MAX_FIELD_LENGTH,
                DirectContextPolicy.MAX_FIELD_LENGTH, -1, false)))
    }
    @Test fun editorMayAddFlagBitsButNotChangeClassOrVariation() {
        // Values observed for Google Keep's note field: same class/variation, one extra editor flag.
        val context = EditorSurrounding("", 0, 0, 0, false)
        val keep = EditorIdentity("notes", 7, null, 2801665, null)
        assertTrue(DirectContextPolicy.matches(target.copy(inputType = 704513, length = 0, start = 0, end = 0,
            contentHash = TargetPolicy.hash("")), keep, context))
        assertFalse(DirectContextPolicy.sameEditor(target.copy(inputType = 704513), keep.copy(inputType = 2801665 or 0x80)))
    }
    @Test fun commitPlanKeepsEveryExistingCharacter() {
        val plain = DirectContextPolicy.plan(EditorSurrounding("abc def", 3, 3, 0, false), " X")!!
        assertEquals(CommitPlan(" X", "abc X def", 5), plain)
        // Cursor inside a composed word: the whole composition is re-sent with the dictation inside it.
        val inside = DirectContextPolicy.plan(EditorSurrounding("abc def", 2, 2, 0, false, 0, 3), "X")!!
        assertEquals(CommitPlan("abXc", "abXc def", 4), inside)
        assertNull(DirectContextPolicy.plan(EditorSurrounding("abc def", 3, 5, 0, false), "X"))
        assertNull(DirectContextPolicy.plan(EditorSurrounding("abc def", 3, 3, 0, false, 4, 7), "X"))
    }
}
