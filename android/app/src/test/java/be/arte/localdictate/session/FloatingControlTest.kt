package be.arte.localdictate.session

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import android.view.WindowManager
import org.robolectric.RuntimeEnvironment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowWindowManagerImpl
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper
import java.io.File

/** Real overlay views under Robolectric: every state renders and the bubble can be hidden and shown again. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class FloatingControlTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val windows: List<View> get() =
        Shadow.extract<ShadowWindowManagerImpl>(context.getSystemService(WindowManager::class.java)).views

    private fun snapshot(view: View, name: String) {
        view.measure(View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        view.layout(0, 0, view.measuredWidth, view.measuredHeight)
        val bitmap = Bitmap.createBitmap(maxOf(1, view.measuredWidth), maxOf(1, view.measuredHeight), Bitmap.Config.ARGB_8888)
        Canvas(bitmap).apply { drawColor(Color.rgb(28, 22, 20)); view.draw(this) }
        System.getenv("BUBBLE_SNAPSHOTS")?.let { dir ->
            File(dir).mkdirs()
            File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    @Test fun everyStateRendersAndTheButtonsMatchTheState() {
        var started = 0; var confirmed = 0; var cancelled = 0
        val bubble = FloatingControl(context, { started++ }, { confirmed++ }, { cancelled++ }, {})
        val root = windows.single()
        val states = listOf(
            "loading" to DictationState(phase = Phase.LOADING),
            "idle" to DictationState(phase = Phase.ARMED),
            "waiting-mic" to DictationState(phase = Phase.RECORDING),
            "recording" to DictationState(phase = Phase.RECORDING, micLive = true),
            "processing" to DictationState(phase = Phase.PROCESSING),
            "not-inserted" to DictationState(phase = Phase.ARMED, notice = "Non inséré • texte copié, collez-le"),
            "kept-text" to DictationState(phase = Phase.ARMED, transcript = "texte"),
            "last-minute" to DictationState(phase = Phase.RECORDING, micLive = true, durationMs = 855_000),
            "limit-reached" to DictationState(phase = Phase.PROCESSING, durationMs = 900_000),
        )
        for ((name, state) in states) {
            bubble.render(state)
            if (name == "recording") repeat(11) { bubble.level(0.02f * it); ShadowLooper.idleMainLooper() }
            ShadowLooper.idleMainLooper()
            snapshot(root, name)
        }
        fun screenKept() = (root.layoutParams as WindowManager.LayoutParams).flags and
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0
        bubble.render(DictationState(phase = Phase.ARMED))
        assertFalse(screenKept())
        bubble.render(DictationState(phase = Phase.RECORDING, micLive = true))
        assertTrue(screenKept()) // A long dictation is not cut by the screen timeout.
        bubble.render(DictationState(phase = Phase.PROCESSING))
        assertTrue(screenKept())
        bubble.render(DictationState(phase = Phase.ARMED))
        assertFalse(screenKept())
        bubble.render(DictationState(phase = Phase.RECORDING, micLive = true))
        val buttons = mutableListOf<View>()
        fun collect(view: View) {
            if (view.contentDescription != null) buttons += view
            if (view is android.view.ViewGroup) for (i in 0 until view.childCount) collect(view.getChildAt(i))
        }
        collect(root)
        buttons.first { it.contentDescription.startsWith("Annuler") }.performClick()
        buttons.first { it.contentDescription == "Terminer et insérer au curseur" && it is android.widget.TextView }.performClick()
        assertEquals(1, cancelled); assertEquals(1, confirmed); assertEquals(0, started)
        bubble.close()
        assertTrue(windows.isEmpty())
        bubble.show()
        assertEquals(1, windows.size)
        bubble.close()
    }

    @Test fun lastMinuteTurnsThePillRedWithAPersistentCountdown() {
        val bubble = FloatingControl(context, {}, {}, {}, {})
        val root = windows.single()
        val views = mutableListOf<View>()
        fun collect(view: View) {
            views += view
            if (view is android.view.ViewGroup) for (i in 0 until view.childCount) collect(view.getChildAt(i))
        }
        bubble.render(DictationState(phase = Phase.RECORDING, micLive = true, durationMs = 839_000))
        collect(root)
        val center = views.first { it is android.widget.FrameLayout && it.contentDescription != null }
        fun color() = (center.background as android.graphics.drawable.GradientDrawable).color!!.defaultColor
        fun status() = views.filterIsInstance<android.widget.TextView>()
            .firstOrNull { it.visibility == View.VISIBLE && it.text.length > 2 }?.text?.toString()
        bubble.render(DictationState(phase = Phase.RECORDING, micLive = true, durationMs = 839_000))
        val normal = color()
        assertEquals(null, status())
        bubble.render(DictationState(phase = Phase.RECORDING, micLive = true, durationMs = 840_000))
        val red = color()
        assertTrue(red != normal)
        assertEquals("Arrêt automatique dans 1:00 • texte conservé", status())
        bubble.render(DictationState(phase = Phase.RECORDING, micLive = true, durationMs = 885_000))
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(10))
        assertEquals("Arrêt automatique dans 0:15 • texte conservé", status()) // Never faded while it applies.
        assertEquals(red, color())
        bubble.render(DictationState(phase = Phase.PROCESSING, durationMs = 900_000))
        assertEquals(normal, color())
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(10))
        assertEquals("15 minutes atteintes • micro coupé, texte en traitement", status())
        bubble.render(DictationState(phase = Phase.ARMED, notice = "Non inséré • texte copié, collez-le"))
        assertEquals("Non inséré • texte copié, collez-le", status())
        bubble.close()
    }

    @Test fun centersAtBottomWithLiveSubtitlesWhileDictatingAndReturnsToEdgeAtRest() {
        val bubble = FloatingControl(context, {}, {}, {}, {})
        val root = windows.single()
        fun measureAndIdle() {
            ShadowLooper.idleMainLooper()
            root.measure(View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            root.layout(0, 0, root.measuredWidth, root.measuredHeight)
            ShadowLooper.idleMainLooper()
        }
        val subtitle = root.findViewWithTag<android.widget.TextView>("live-subtitle")
        val screenW = context.resources.displayMetrics.widthPixels

        bubble.render(DictationState(phase = Phase.ARMED))
        measureAndIdle()
        val restX = (root.layoutParams as WindowManager.LayoutParams).x
        val restY = (root.layoutParams as WindowManager.LayoutParams).y
        assertEquals(View.GONE, subtitle.visibility)

        bubble.render(DictationState(
            phase = Phase.RECORDING,
            micLive = true,
            transcript = "Bonjour tout le monde",
            livePartial = "en train de parler",
        ))
        repeat(6) { bubble.level(0.25f); ShadowLooper.idleMainLooper() }
        measureAndIdle()
        snapshot(root, "recording-subtitles")
        val activeX = (root.layoutParams as WindowManager.LayoutParams).x
        val activeY = (root.layoutParams as WindowManager.LayoutParams).y
        assertEquals((screenW - root.width) / 2, activeX)
        assertTrue(activeY > restY)
        assertEquals(View.VISIBLE, subtitle.visibility)
        assertEquals("Bonjour tout le monde en train de parler", subtitle.text.toString())

        // Turning off showSubtitles hides the subtitle card immediately while keeping the pill centered.
        bubble.render(DictationState(
            phase = Phase.RECORDING,
            micLive = true,
            transcript = "Bonjour tout le monde",
            livePartial = "en train de parler",
            showSubtitles = false,
        ))
        measureAndIdle()
        assertEquals(View.GONE, subtitle.visibility)

        // Returning to ARMED hides the subtitle (even if uninserted text is kept) and docks back to the right edge.
        bubble.render(DictationState(phase = Phase.ARMED, transcript = "Texte conservé"))
        measureAndIdle()
        assertEquals(View.GONE, subtitle.visibility)
        assertEquals(restX + 56, (root.layoutParams as WindowManager.LayoutParams).x + root.width)
        assertEquals(restY, (root.layoutParams as WindowManager.LayoutParams).y)

        bubble.render(DictationState(phase = Phase.ARMED))
        measureAndIdle()
        assertEquals(restX, (root.layoutParams as WindowManager.LayoutParams).x)
        assertEquals(restY, (root.layoutParams as WindowManager.LayoutParams).y)
        bubble.close()
    }

    @Test fun subtitleTextTruncatesCleanlyOnWordBoundaries() {
        assertEquals(SubtitleParts(false, "", ""), SubtitleText.split("", ""))
        assertEquals(SubtitleParts(false, "Bonjour.", "suite"), SubtitleText.split("  Bonjour. ", " suite "))
        val longConfirmed = (1..30).joinToString(" ") { "mot$it" }
        val parts = SubtitleText.split(longConfirmed, "fin en direct", maxChars = 48)
        assertTrue(parts.truncated)
        assertEquals("fin en direct", parts.partial)
        assertTrue(parts.confirmed.endsWith("mot30"))
        assertTrue(parts.confirmed.length + 1 + parts.partial.length <= 48)
    }
}
