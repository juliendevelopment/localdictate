import ctypes
import os
import shutil
import subprocess
import sys
import unittest

from localdictate.bubble import (BOTTOM_MARGIN, WINDOW_HEIGHT, WINDOW_WIDTH, WaveAnimator, split_subtitle,
                                 tail_words)


class SubtitleFormatTest(unittest.TestCase):
    def test_empty_and_short_subtitles(self):
        self.assertEqual(split_subtitle("", ""), (False, "", ""))
        self.assertEqual(split_subtitle("  Bonjour   tout le monde ", ""), (False, "Bonjour tout le monde", ""))
        self.assertEqual(split_subtitle("", " en cours "), (False, "", "en cours"))
        self.assertEqual(split_subtitle("Bonjour.", "comment ça va"), (False, "Bonjour.", "comment ça va"))
        self.assertEqual(split_subtitle("", "… suite de la phrase"), (True, "", "suite de la phrase"))
        self.assertEqual(split_subtitle("", "…"), (False, "", ""))

    def test_long_subtitle_keeps_tail_on_word_boundary(self):
        truncated, tail = tail_words("un deux trois quatre cinq six sept", 16)
        self.assertTrue(truncated)
        self.assertEqual(tail, "cinq six sept")

        confirmed = " ".join(f"phrase{i}" for i in range(30))
        truncated, vis_confirmed, vis_partial = split_subtitle(confirmed, "fin en direct", max_chars=50)
        self.assertTrue(truncated)
        self.assertEqual(vis_partial, "fin en direct")
        self.assertTrue(vis_confirmed.endswith("phrase29"))
        self.assertLessEqual(len(vis_confirmed) + 1 + len(vis_partial), 50)


class WaveAnimatorTest(unittest.TestCase):
    def test_silence_stays_calm_and_speech_peaks_near_center(self):
        anim = WaveAnimator()
        for _ in range(10):
            bars = anim.step(0.0, "recording")
        self.assertTrue(all(v < 0.01 for v in bars))

        for _ in range(8):
            bars = anim.step(0.4, "recording")
        mid = len(bars) // 2
        self.assertGreater(bars[mid], 0.35)
        self.assertGreater(bars[mid], bars[0])
        self.assertGreater(bars[mid], bars[-1])

        anim.reset()
        self.assertEqual(anim.bars, [0.0] * anim.count)

    def test_processing_mode_creates_gentle_motion(self):
        anim = WaveAnimator()
        for _ in range(6):
            bars = anim.step(0.0, "processing")
        self.assertTrue(any(v > 0.08 for v in bars))


@unittest.skipUnless(shutil.which("Xvfb"), "Xvfb not installed")
class BubbleX11WindowTest(unittest.TestCase):
    def test_x11_override_redirect_position_and_subtitles(self):
        # Run in an isolated subprocess so opening a dedicated Xvfb display never mutates other GTK tests.
        script = f"""
import ctypes, os, time, warnings, gi
gi.require_version("Gtk", "4.0")
gi.require_version("GdkX11", "4.0")
from gi.repository import GLib
from localdictate.bubble import DictationBubble, _XWindowAttributes
from localdictate.controller import Snapshot, State

ctx = GLib.MainContext.default()
bubble = DictationBubble(level_source=lambda: 0.3, show_subtitles=lambda: True)
assert bubble.available, "bubble should be available under Xvfb"
assert bubble.backend == "x11", bubble.backend

bubble.update(Snapshot(state=State.RECORDING, seconds=5, text="Texte <sûr>", partial="suite & fin"))
for _ in range(25):
    ctx.iteration(False)
    time.sleep(0.01)

assert bubble.window.get_visible()
assert bubble.subtitle_card.get_visible()
assert "Texte <sûr> suite & fin" == bubble.subtitle_label.get_text(), bubble.subtitle_label.get_text()
assert not bubble.pill.has_css_class("ld-pill-warning")

bridge = bubble._bridge
surf = bubble.window.get_surface()
raw = bridge.gtk.gdk_x11_display_get_xdisplay(bridge.ptr(bubble.display))
xid = bridge.gtk.gdk_x11_surface_get_xid(bridge.ptr(surf))
wa = _XWindowAttributes()
bridge.x11.XGetWindowAttributes(raw, xid, ctypes.byref(wa))
assert wa.override_redirect == 1, wa.override_redirect
assert wa.x == (1920 - {WINDOW_WIDTH}) // 2, wa.x
assert wa.y == 1080 - {WINDOW_HEIGHT} - {BOTTOM_MARGIN}, wa.y

bubble.update(Snapshot(state=State.RECORDING, seconds=5, stopping=True))
for _ in range(10):
    ctx.iteration(False)
    time.sleep(0.005)
assert bubble.dot.has_css_class("ld-dot-processing")
assert "…" == bubble.timer.get_text(), bubble.timer.get_text()

bubble.update(Snapshot(state=State.RECORDING, seconds=14 * 60 + 10, text="presque fini"))
for _ in range(10):
    ctx.iteration(False)
    time.sleep(0.005)
assert not bubble.dot.has_css_class("ld-dot-processing")
assert bubble.pill.has_css_class("ld-pill-warning")
assert "−0:50" == bubble.timer.get_text(), bubble.timer.get_text()

bubble.update(Snapshot(state=State.READY))
for _ in range(10):
    ctx.iteration(False)
    time.sleep(0.005)
assert not bubble.window.get_visible()
bubble.close()
"""
        xvfb = subprocess.Popen(
            ["Xvfb", ":97", "-screen", "0", "1920x1080x24"],
            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        try:
            env = dict(os.environ, DISPLAY=":97", GTK_A11Y="none")
            env.pop("WAYLAND_DISPLAY", None)
            for _ in range(20):
                if os.path.exists("/tmp/.X11-unix/X97"):
                    break
                import time
                time.sleep(0.05)
            result = subprocess.run(
                [sys.executable, "-W", "ignore", "-c", script],
                env=env, cwd=os.path.dirname(os.path.dirname(__file__)),
                capture_output=True, text=True, timeout=20)
            self.assertEqual(result.returncode, 0, msg=result.stderr or result.stdout)
        finally:
            xvfb.terminate()
            xvfb.wait()


if __name__ == "__main__":
    unittest.main()
