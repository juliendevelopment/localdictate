import json
import os
import stat
import tempfile
import unittest
from pathlib import Path

import numpy as np

from localdictate.history import History
from localdictate.paths import (autostart_path, desktop_quote, localdictate_executable, render_desktop_entry,
                                set_autostart)
from localdictate.settings import Settings, load_settings, save_settings
from localdictate.vocabulary import MAX_ENTRIES, Replacement, Vocabulary, VocabularyStore, vocabulary_summary
from localdictate.wav import WavWriter, read_wav, repair_header


class WavTest(unittest.TestCase):
    def test_write_read_and_private_mode(self):
        with tempfile.TemporaryDirectory() as directory:
            path = os.path.join(directory, "a.wav")
            writer = WavWriter(path)
            writer.write(np.full(16_000, 0.25, dtype=np.float32))
            writer.close()
            self.assertEqual(stat.S_IMODE(os.stat(path).st_mode), 0o600)
            data = read_wav(path)
            self.assertEqual(data.size, 16_000)
            self.assertAlmostEqual(float(data[0]), 0.25, places=3)

    def test_crash_leaves_repairable_file(self):
        with tempfile.TemporaryDirectory() as directory:
            path = os.path.join(directory, "a.wav")
            writer = WavWriter(path, sync_seconds=3600)
            writer.write(np.zeros(800, dtype=np.float32))
            writer.file.flush()  # Simulated crash: header still says 0 samples.
            self.assertEqual(read_wav(path).size, 800)
            self.assertEqual(repair_header(path), 800)
            writer.file.close()


class HistoryTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.history = History(Path(self.directory.name) / "history")

    def tearDown(self):
        self.directory.cleanup()

    def test_entry_lifecycle(self):
        entry = self.history.create("Micro USB")
        writer = entry.open_audio()
        writer.write(np.zeros(1600, dtype=np.float32))
        writer.close()
        entry.set_text("Bonjour")
        entry.update(state="done", insertion="pasted", duration_ms=100)
        loaded = self.history.get(entry.id)
        self.assertEqual(loaded.text(), "Bonjour")
        self.assertEqual(loaded.meta.insertion, "pasted")
        self.assertTrue(loaded.has_audio())
        self.assertEqual(stat.S_IMODE(os.stat(entry.directory).st_mode), 0o700)
        with self.assertRaises(ValueError):
            entry.update(state="bogus")

    def test_prune_keeps_unfinished_and_protected(self):
        ids = []
        for index in range(5):
            entry = self.history.create()
            entry.meta.created = 1000 + index
            entry.update(state="done" if index else "recording")
            ids.append(entry.id)
        removed = self.history.prune(2, keep={ids[1]})
        remaining = {e.id for e in self.history.entries()}
        self.assertEqual(removed, 1)
        self.assertEqual(remaining, {ids[0], ids[1], ids[3], ids[4]})

    def test_recover_marks_interrupted_and_repairs_audio(self):
        entry = self.history.create()
        writer = entry.open_audio()
        writer.sync_seconds = 3600
        writer.write(np.zeros(3200, dtype=np.float32))
        writer.file.flush()
        entry.set_text("début")
        recovered = self.history.recover()
        self.assertEqual([e.id for e in recovered], [entry.id])
        loaded = self.history.get(entry.id)
        self.assertEqual(loaded.meta.state, "interrupted")
        self.assertEqual(loaded.meta.duration_ms, 200)
        self.assertEqual(loaded.text(), "début")
        writer.file.close()

    def test_get_rejects_traversal_and_corrupt_meta(self):
        self.assertIsNone(self.history.get("../x"))
        bad = self.history.root / "bad"
        bad.mkdir()
        (bad / "meta.json").write_text("{nope")
        self.assertEqual(self.history.entries(), [])


class SettingsTest(unittest.TestCase):
    def test_invalid_values_fall_back(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "settings.json"
            path.write_text(json.dumps({"gain_db": 99, "auto_gain": "yes", "paste_keys": "rm -rf",
                                        "history_limit": True, "input_device": 3, "vad_threshold": 0.3,
                                        "show_bubble": "no", "show_subtitles": False}))
            settings = load_settings(path)
            self.assertEqual(settings.gain_db, 30.0)
            self.assertTrue(settings.auto_gain)
            self.assertEqual(settings.paste_keys, "ctrl-v")
            self.assertEqual(settings.history_limit, 50)
            self.assertIsNone(settings.input_device)
            self.assertEqual(settings.vad_threshold, 0.3)
            self.assertTrue(settings.show_bubble)
            self.assertFalse(settings.show_subtitles)

    def test_round_trip(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "settings.json"
            save_settings(Settings(gain_db=6, input_device="node.name=x", input_device_label="X"), path)
            loaded = load_settings(path)
            self.assertEqual((loaded.gain_db, loaded.input_device), (6.0, "node.name=x"))
            self.assertEqual(stat.S_IMODE(os.stat(path).st_mode), 0o600)
            self.assertEqual(load_settings(Path(directory) / "missing.json"), Settings())


class VocabularyTest(unittest.TestCase):
    def test_lines_are_hotwords_or_replacements(self):
        vocabulary = Vocabulary.parse("\n".join([
            "# mes mots",
            "Parakeet",
            "",
            "  Paseo",
            "para kit => Parakeet",
            "local dictée=>LocalDictate",
        ]))
        self.assertEqual(vocabulary.hotwords, ("Parakeet", "Paseo", "LocalDictate"))
        self.assertEqual(
            vocabulary.replacements,
            (Replacement("para kit", "Parakeet"), Replacement("local dictée", "LocalDictate")),
        )
        # Only "Paseo" is a word alone: the others are the wanted side of a replacement.
        self.assertEqual(vocabulary.standalone_words, 1)

    def test_replacements_match_whole_words_ignoring_case_and_spacing(self):
        vocabulary = Vocabulary.parse("para kit => Parakeet\npara => PARA\nkit => Kit\nlocal dictée => LocalDictate")
        self.assertEqual(
            vocabulary.apply("Le modèle para kit marche, Para   kit et local dictée aussi."),
            "Le modèle Parakeet marche, Parakeet et LocalDictate aussi.",
        )
        # Never inside a longer word.
        self.assertEqual(vocabulary.apply("parapluie et kitesurf"), "parapluie et kitesurf")
        self.assertEqual(vocabulary.apply("édélocal dictée"), "édélocal dictée")
        self.assertEqual(vocabulary.apply("para puis kit."), "PARA puis Kit.")
        self.assertEqual(vocabulary.apply("rien à changer"), "rien à changer")

    def test_replacement_text_is_literal_even_with_regex_characters(self):
        vocabulary = Vocabulary.parse("c plus plus => C++ ($1) \\1\na.b => x")
        self.assertEqual(vocabulary.apply("du c plus plus et aXb"), "du C++ ($1) \\1 et aXb")
        self.assertEqual(vocabulary.apply("a.b"), "x")

    def test_unusable_lines_are_skipped_and_separators_cleaned(self):
        vocabulary = Vocabulary.parse("=> rien\nrien =>\n" + "x" * 61 + "\nTCP/IP\nmot :3\nmot => mot")
        self.assertEqual(vocabulary.hotwords, ("TCP IP", "mot 3", "mot"))
        self.assertEqual(vocabulary.replacements, ())
        self.assertEqual(Vocabulary.parse("  \n# seul commentaire").standalone_words, 0)
        self.assertTrue(Vocabulary.parse("").is_empty)

    def test_entry_count_is_bounded(self):
        vocabulary = Vocabulary.parse("\n".join(f"mot{i}" for i in range(1, 401)))
        self.assertEqual(len(vocabulary.hotwords), MAX_ENTRIES)

    def test_store_keeps_text_as_typed_and_survives_missing_file(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "sub" / "vocabulary.txt"
            store = VocabularyStore(path)
            self.assertEqual(store.read(), "")
            self.assertTrue(store.load().is_empty)
            store.write("Parakeet\npara kit => Parakeet\n")
            self.assertEqual(store.read(), "Parakeet\npara kit => Parakeet\n")
            self.assertEqual(stat.S_IMODE(os.stat(path.parent).st_mode), 0o700)
            self.assertEqual(stat.S_IMODE(os.stat(path).st_mode), 0o600)
            self.assertEqual(store.load().hotwords, ("Parakeet",))
            self.assertIn("2 remplacement(s)", vocabulary_summary(Vocabulary.parse("a => b\nc => d"), saved=True))


class PathsDesktopTest(unittest.TestCase):
    def test_desktop_quote_and_render_desktop_entry(self):
        self.assertEqual(desktop_quote("/home/user/.local/bin/localdictate"), "/home/user/.local/bin/localdictate")
        self.assertEqual(desktop_quote('/tmp/my "app"/$bin/localdictate'), r'"/tmp/my \"app\"/\$bin/localdictate"')
        template = "[Desktop Entry]\nExec=localdictate\n[Desktop Action toggle]\nExec=localdictate --toggle\n"
        rendered = render_desktop_entry(template, "/home/u/.local/bin/localdictate")
        self.assertEqual(
            rendered,
            "[Desktop Entry]\nExec=/home/u/.local/bin/localdictate\n"
            "[Desktop Action toggle]\nExec=/home/u/.local/bin/localdictate --toggle\n",
        )

    def test_localdictate_executable_and_autostart_migration(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            fake_home = root / "home"
            launcher = fake_home / ".local" / "bin" / "localdictate"
            launcher.parent.mkdir(parents=True)
            launcher.write_text("#!/bin/sh\n", encoding="utf-8")
            launcher.chmod(0o755)

            self.assertEqual(localdictate_executable(which=lambda _name: None, home=fake_home), str(launcher))
            self.assertEqual(localdictate_executable(which=lambda _name: None, home=root / "empty"), "localdictate")

            config_home = root / "xdg-config"
            previous = os.environ.get("XDG_CONFIG_HOME")
            os.environ["XDG_CONFIG_HOME"] = str(config_home)
            try:
                path = autostart_path()
                self.assertEqual(path, config_home / "autostart" / "be.arte.LocalDictate.desktop")
                spaced = root / "my bin" / "localdictate"
                set_autostart(True, executable=str(spaced))
                content = path.read_text(encoding="utf-8")
                self.assertIn(f'Exec="{spaced}" --background\n', content)
                self.assertIn("StartupNotify=false\n", content)
                self.assertNotIn("NoDisplay=true", content)
                set_autostart(False)
                self.assertFalse(path.exists())
            finally:
                if previous is None:
                    os.environ.pop("XDG_CONFIG_HOME", None)
                else:
                    os.environ["XDG_CONFIG_HOME"] = previous


if __name__ == "__main__":
    unittest.main()
