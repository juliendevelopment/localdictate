import tempfile
import threading
import time
import unittest
from pathlib import Path

import numpy as np

from localdictate.controller import Controller, State
from localdictate.history import History
from localdictate.settings import Settings
from localdictate.vocabulary import VocabularyStore
from tests.fakes import CountingEngine, FakeCapture, FakePaster, Loop


class FakeMedia:
    def __init__(self):
        self.calls = []

    def pause(self):
        self.calls.append("pause")

    def resume(self):
        self.calls.append("resume")


class ReadyStore:
    def __init__(self, ready=True):
        self._ready = ready

    def ready(self):
        return self._ready

    def files(self):
        return None


class ControllerTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.history = History(Path(self.directory.name) / "history")
        self.loop = Loop()
        self.paster = FakePaster()
        self.notifications = []
        self.capture_options = {}
        self.media = FakeMedia()

    def tearDown(self):
        self.directory.cleanup()

    def controller(self, ready=True, engine=None, settings=None):
        engine = engine or CountingEngine()
        controller = Controller(
            settings or Settings(stop_delay_ms=0), self.history, ReadyStore(ready),
            capture_factory=lambda on_block, on_error: FakeCapture(on_block, on_error, **self.capture_options),
            engine_loader=lambda files: engine, paster=self.paster,
            notify=lambda title, body: self.notifications.append(title),
            dispatch=self.loop.dispatch, timer=self.loop.timer, save=lambda settings: None, media=self.media)
        controller.startup()
        return controller

    def test_press_dictate_press_pastes_and_keeps_recording(self):
        controller = self.controller()
        self.assertTrue(self.loop.pump(lambda: controller.snapshot.state == State.READY))
        controller.toggle()
        self.assertEqual(controller.snapshot.state, State.RECORDING)
        session = controller._session
        session["capture"].thread.join(5)
        controller.toggle()
        self.assertTrue(self.loop.pump(lambda: controller.snapshot.state == State.READY))
        self.assertEqual(self.paster.calls, [("mot1 mot2 mot3 mot4 mot5 mot6 mot7 mot8 mot9 mot10", True, "ctrl-v")])
        [entry] = self.history.entries()
        self.assertEqual((entry.meta.state, entry.meta.insertion), ("done", "pasted"))
        self.assertEqual(entry.text(), self.paster.calls[0][0])
        self.assertEqual(entry.meta.duration_ms, 1000)
        self.assertTrue(entry.has_audio())
        self.assertIn("Diagnostic", controller.snapshot.diagnostic)
        self.assertEqual(self.media.calls, ["pause", "resume"])

    def test_media_not_paused_when_disabled_and_resumed_after_failure(self):
        controller = self.controller(settings=Settings(pause_media=False))
        self.loop.pump(lambda: controller.snapshot.state == State.READY)
        controller.toggle()
        controller._session["capture"].thread.join(5)
        controller.cancel()
        self.loop.pump(lambda: controller.snapshot.state == State.READY)
        self.assertEqual(self.media.calls, ["resume"])
        self.media.calls.clear()
        self.capture_options = {"fail_start": True}
        controller.settings.pause_media = True
        controller.toggle()
        self.loop.pump(lambda: controller.snapshot.state == State.READY)
        self.assertEqual(self.media.calls, ["resume"])  # Never paused: the microphone did not open.

    def test_stop_delay_keeps_microphone_open_then_pastes(self):
        controller = self.controller(settings=Settings())
        self.assertEqual(controller.settings.stop_delay_ms, 500)
        self.loop.pump(lambda: controller.snapshot.state == State.READY)
        controller.toggle()
        session = controller._session
        session["capture"].thread.join(5)
        controller.toggle()
        # Still recording during the delay: microphone open, media still paused, nothing pasted.
        self.assertEqual(controller.snapshot.state, State.RECORDING)
        self.assertFalse(session["capture"].stopped.is_set())
        self.assertEqual(self.media.calls, ["pause"])
        self.assertIn("Fin de la phrase", controller.snapshot.message)
        self.assertFalse(self.loop.timers[-1]())
        self.assertTrue(session["capture"].stopped.is_set())
        self.assertTrue(self.loop.pump(lambda: controller.snapshot.state == State.READY))
        self.assertEqual(len(self.paster.calls), 1)
        self.assertEqual(self.media.calls, ["pause", "resume"])

    def test_cancel_or_second_press_during_stop_delay_stops_at_once(self):
        for second in ("cancel", "toggle"):
            self.paster.calls.clear()
            controller = self.controller(settings=Settings(stop_delay_ms=2000))
            self.loop.pump(lambda: controller.snapshot.state == State.READY)
            controller.toggle()
            session = controller._session
            session["capture"].thread.join(5)
            controller.toggle()
            self.assertFalse(session["capture"].stopped.is_set())
            getattr(controller, second)()
            self.assertTrue(session["capture"].stopped.is_set())
            self.assertTrue(self.loop.pump(lambda: controller.snapshot.state == State.READY))
            self.assertEqual(len(self.paster.calls), 1 if second == "toggle" else 0)

    def test_cancel_keeps_text_without_pasting(self):
        controller = self.controller()
        self.loop.pump(lambda: controller.snapshot.state == State.READY)
        controller.toggle()
        controller._session["capture"].thread.join(5)
        controller.cancel()
        self.assertTrue(self.loop.pump(lambda: controller.snapshot.state == State.READY))
        self.assertEqual(self.paster.calls, [])
        [entry] = self.history.entries()
        self.assertEqual(entry.meta.state, "cancelled")
        self.assertTrue(entry.text())

    def test_recording_starts_while_model_loads(self):
        controller = self.controller()
        self.assertEqual(controller.snapshot.state, State.LOADING)
        controller.toggle()
        self.assertEqual(controller.snapshot.state, State.RECORDING)
        controller._session["capture"].thread.join(5)
        controller.toggle()
        self.assertTrue(self.loop.pump(lambda: controller.snapshot.state == State.READY))
        self.assertEqual(len(self.paster.calls), 1)

    def test_no_model_does_not_open_microphone(self):
        controller = self.controller(ready=False)
        controller.toggle()
        self.assertEqual(controller.snapshot.state, State.NO_MODEL)
        self.assertEqual(self.history.entries(), [])
        self.assertIn("Modèle non préparé", self.notifications)

    def test_microphone_failure_reported_and_nothing_pasted(self):
        self.capture_options = {"fail_start": True}
        controller = self.controller()
        self.loop.pump(lambda: controller.snapshot.state == State.READY)
        controller.toggle()
        self.assertTrue(self.loop.pump(lambda: controller.snapshot.state == State.READY))
        self.assertIn("Micro inaccessible", controller.snapshot.message)
        self.assertEqual(self.paster.calls, [])
        self.assertEqual(self.history.entries()[0].meta.state, "failed")

    def test_recognition_failure_copies_partial_text_without_pasting(self):
        controller = self.controller(engine=CountingEngine(fail_at=4))
        self.loop.pump(lambda: controller.snapshot.state == State.READY)
        controller.toggle()
        controller._session["capture"].thread.join(5)
        self.assertTrue(self.loop.pump(lambda: controller.snapshot.state == State.READY))
        self.assertEqual(self.paster.calls, [("mot1 mot2 mot3", False, "ctrl-v")])
        self.assertEqual(self.history.entries()[0].meta.state, "failed")

    def test_silent_microphone_watchdog(self):
        self.capture_options = {"blocks": 0}
        controller = self.controller()
        self.loop.pump(lambda: controller.snapshot.state == State.READY)
        controller.toggle()
        controller._session["pipeline"].last_audio = time.monotonic() - 10
        tick = self.loop.timers[-1]
        self.assertFalse(tick())
        self.assertTrue(self.loop.pump(lambda: controller.snapshot.state == State.READY))
        self.assertIn("Aucun son", self.history.entries()[0].meta.message)

    def test_retranscribe_uses_saved_recording(self):
        controller = self.controller()
        self.loop.pump(lambda: controller.snapshot.state == State.READY)
        controller.toggle()
        controller._session["capture"].thread.join(5)
        controller.cancel()
        self.loop.pump(lambda: controller.snapshot.state == State.READY)
        [entry] = self.history.entries()
        results = []
        self.assertTrue(controller.retranscribe(entry.id, results.append))
        self.assertFalse(controller.retranscribe(entry.id))  # Busy.
        self.assertTrue(self.loop.pump(lambda: results))
        self.assertEqual(results, [None])
        self.assertEqual(self.history.get(entry.id).text(), "mot11 mot12 mot13 mot14 mot15 mot16 mot17 mot18 mot19 mot20")

    def test_history_is_pruned(self):
        controller = self.controller(settings=Settings(history_limit=2, stop_delay_ms=0))
        self.loop.pump(lambda: controller.snapshot.state == State.READY)
        for _ in range(3):
            controller.toggle()
            controller._session["capture"].thread.join(5)
            controller.toggle()
            self.assertTrue(self.loop.pump(lambda: controller.snapshot.state == State.READY))
        self.assertEqual(len(self.history.entries()), 2)

    def test_live_subtitle_snapshots_update_during_recording_and_clear_when_done(self):
        seen_texts = []
        controller = self.controller(settings=Settings(stop_delay_ms=0, show_subtitles=True))
        controller.listeners.append(lambda snap: seen_texts.append((snap.state, snap.text, snap.partial)))
        self.loop.pump(lambda: controller.snapshot.state == State.READY)
        controller.toggle()
        controller._session["capture"].thread.join(5)
        self.assertTrue(self.loop.pump(lambda: "mot10" in controller.snapshot.text))
        self.assertGreater(controller.live_level, 0.0)
        controller.toggle()
        self.assertTrue(self.loop.pump(lambda: controller.snapshot.state == State.READY))
        self.assertEqual((controller.snapshot.text, controller.snapshot.partial), ("", ""))
        self.assertEqual(controller.live_level, 0.0)
        self.assertTrue(any(state == State.RECORDING and "mot1" in text for state, text, _ in seen_texts))

    def test_vocabulary_replacements_apply_to_dictation_live_subtitles_and_retranscribe(self):
        seen_texts = []
        store = VocabularyStore(Path(self.directory.name) / "vocabulary.txt")
        controller = Controller(
            Settings(stop_delay_ms=0, show_subtitles=True), self.history, ReadyStore(True),
            capture_factory=lambda on_block, on_error: FakeCapture(on_block, on_error),
            engine_loader=lambda files: CountingEngine(), paster=self.paster,
            vocabulary_store=store,
            notify=lambda title, body: self.notifications.append(title),
            dispatch=self.loop.dispatch, timer=self.loop.timer, save=lambda settings: None, media=self.media)
        controller.startup()
        controller.listeners.append(lambda snap: seen_texts.append((snap.state, snap.text, snap.partial)))
        self.assertTrue(self.loop.pump(lambda: controller.snapshot.state == State.READY))

        raw = "Parakeet\nmot1 => Premier\nmot10 => Dernier\nmot11 => Onze"
        message = controller.save_vocabulary(raw)
        self.assertEqual(store.read(), raw)
        self.assertIn("3 remplacement(s)", message)
        self.assertIn("1 ligne(s) sans « => » : sans effet.", message)
        self.assertEqual(controller.snapshot.message, message)

        controller.toggle()
        controller._session["capture"].thread.join(5)
        self.assertTrue(self.loop.pump(lambda: "Dernier" in controller.snapshot.text))
        self.assertTrue(any(state == State.RECORDING and "Premier" in text for state, text, _ in seen_texts))

        controller.toggle()
        self.assertTrue(self.loop.pump(lambda: controller.snapshot.state == State.READY))
        expected = "Premier mot2 mot3 mot4 mot5 mot6 mot7 mot8 mot9 Dernier"
        self.assertEqual(self.paster.calls, [(expected, True, "ctrl-v")])
        [entry] = self.history.entries()
        self.assertEqual(entry.text(), expected)

        results = []
        self.assertTrue(controller.retranscribe(entry.id, results.append))
        self.assertTrue(self.loop.pump(lambda: results))
        self.assertEqual(results, [None])
        self.assertEqual(self.history.get(entry.id).text(),
                         "Onze mot12 mot13 mot14 mot15 mot16 mot17 mot18 mot19 mot20")

    def test_vocabulary_applies_to_live_unsegmented_partial_subtitle(self):
        class PartialCapture:
            def __init__(self, on_block, on_error):
                self.on_block = on_block
                self.stopped = threading.Event()
                self.device_found = True

            def start(self, device):
                self.on_block(np.full(800, 0.1, dtype=np.float32), time.monotonic())

            def stop(self):
                self.stopped.set()

        class StaticEngine(CountingEngine):
            def recognize(self, samples):
                return "para kit"

        controller = Controller(
            Settings(stop_delay_ms=0, show_subtitles=True), self.history, ReadyStore(True),
            capture_factory=lambda on_block, on_error: PartialCapture(on_block, on_error),
            engine_loader=lambda files: StaticEngine(), paster=self.paster,
            vocabulary_store=VocabularyStore(Path(self.directory.name) / "vocabulary.txt"),
            notify=lambda title, body: self.notifications.append(title),
            dispatch=self.loop.dispatch, timer=self.loop.timer, save=lambda settings: None, media=self.media)
        controller.startup()
        self.assertTrue(self.loop.pump(lambda: controller.snapshot.state == State.READY))
        controller.save_vocabulary("para kit => Parakeet")

        controller.toggle()
        self.assertTrue(self.loop.pump(lambda: controller.snapshot.partial == "Parakeet"))
        controller.toggle()
        self.assertTrue(self.loop.pump(lambda: controller.snapshot.state == State.READY))
        self.assertEqual(self.paster.calls, [("Parakeet", True, "ctrl-v")])

    def test_stop_press_immediately_marks_stopping_and_halts_previews_during_delay(self):
        controller = self.controller(settings=Settings(stop_delay_ms=500, show_subtitles=True))
        self.assertTrue(self.loop.pump(lambda: controller.snapshot.state == State.READY))
        controller.toggle()
        session = controller._session
        session["capture"].thread.join(5)
        self.assertFalse(controller.snapshot.stopping)
        controller.toggle()
        self.assertEqual(controller.snapshot.state, State.RECORDING)
        self.assertTrue(controller.snapshot.stopping)
        self.assertTrue(session["pipeline"].should_skip_preview())
        self.assertFalse(self.loop.timers[-1]())
        self.assertTrue(self.loop.pump(lambda: controller.snapshot.state == State.READY))
        self.assertFalse(controller.snapshot.stopping)
        self.assertEqual(len(self.paster.calls), 1)

    def test_main_recognition_preempts_preview_lock(self):
        controller = self.controller()
        self.assertTrue(self.loop.pump(lambda: controller.snapshot.state == State.READY))
        samples = np.zeros(800, dtype=np.float32)

        with controller.engine_lock:
            self.assertIsNone(controller._recognize_preview(samples))

        with controller._priority_lock:
            controller._urgent_decodes = 1
        try:
            self.assertIsNone(controller._recognize_preview(samples))
        finally:
            with controller._priority_lock:
                controller._urgent_decodes = 0

        self.assertEqual(controller._recognize_preview(samples), "mot1")


if __name__ == "__main__":
    unittest.main()
