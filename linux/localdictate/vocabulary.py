"""User's own words and whole-word replacements (« Mes mots »), ported from Android Vocabulary.kt."""
from __future__ import annotations

import re
import threading
from dataclasses import dataclass, field
from pathlib import Path
from typing import ClassVar

from .paths import atomic_write, private_dir

MAX_ENTRIES = 300
MAX_ENTRY_CHARS = 60
MAX_TEXT_CHARS = 20_000


@dataclass(frozen=True)
class Replacement:
    heard: str
    wanted: str


def _clean(text: str) -> str | None:
    cleaned = " ".join(text.split())
    if not cleaned or len(cleaned) > MAX_ENTRY_CHARS:
        return None
    return cleaned


def _hotword(text: str) -> str | None:
    return _clean(text.replace("/", " ").replace(":", " "))


@dataclass(frozen=True)
class Vocabulary:
    """User entries from `vocabulary.txt`: `entendu => voulu` replacements and plain word lines.

    Plain word lines are kept as typed, though Parakeet uses greedy search so they have no effect on decoding
    (modified beam search drops whole sentences on long segments). Replacements apply to decoded text.
    """

    hotwords: tuple[str, ...] = ()
    replacements: tuple[Replacement, ...] = ()
    _pattern: re.Pattern[str] | None = field(init=False, repr=False, compare=False)
    _wanted: dict[str, str] = field(init=False, repr=False, compare=False)
    EMPTY: ClassVar["Vocabulary"]

    def __post_init__(self) -> None:
        object.__setattr__(self, "hotwords", tuple(self.hotwords))
        object.__setattr__(self, "replacements", tuple(self.replacements))
        if self.replacements:
            # Longest first, so "para kit" wins over "para"; Unicode letter/digit boundaries keep words intact.
            unique_heard = list(dict.fromkeys(item.heard for item in self.replacements))
            unique_heard.sort(key=len, reverse=True)
            alternatives = "|".join(
                r"\s+".join(re.escape(part) for part in heard.split(" "))
                for heard in unique_heard
            )
            object.__setattr__(
                self,
                "_pattern",
                re.compile(rf"(?<![^\W_])(?:{alternatives})(?![^\W_])", re.IGNORECASE),
            )
            object.__setattr__(
                self,
                "_wanted",
                {item.heard.lower(): item.wanted for item in self.replacements},
            )
        else:
            object.__setattr__(self, "_pattern", None)
            object.__setattr__(self, "_wanted", {})

    @property
    def is_empty(self) -> bool:
        return not self.hotwords and not self.replacements

    @property
    def standalone_words(self) -> int:
        """Lines that are only a word (no `=>`): they have no effect on the text any more."""
        wanted = {item.wanted for item in self.replacements}
        return sum(1 for word in self.hotwords if word not in wanted)

    def apply(self, text: str) -> str:
        if self._pattern is None or not text:
            return text
        return self._pattern.sub(
            lambda match: self._wanted.get(" ".join(match.group(0).split()).lower(), match.group(0)),
            text,
        )

    @classmethod
    def parse(cls, text: str) -> "Vocabulary":
        """Lenient: an unusable line is skipped, never an error that would block a dictation."""
        hotwords: list[str] = []
        replacements: list[Replacement] = []
        for raw in text[:MAX_TEXT_CHARS].splitlines():
            if len(hotwords) + len(replacements) >= MAX_ENTRIES:
                break
            line = raw.strip()
            if not line or line.startswith("#"):
                continue
            arrow = line.find("=>")
            if arrow >= 0:
                heard = _clean(line[:arrow])
                wanted = _clean(line[arrow + 2 :])
                if heard is None or wanted is None:
                    continue
                if heard != wanted:
                    replacements.append(Replacement(heard, wanted))
                word = _hotword(wanted)
                if word is not None and word not in hotwords:
                    hotwords.append(word)
            else:
                word = _hotword(line)
                if word is not None and word not in hotwords:
                    hotwords.append(word)
        return cls(tuple(hotwords), tuple(replacements))


Vocabulary.EMPTY = Vocabulary()


def vocabulary_summary(vocabulary: Vocabulary, *, saved: bool = False) -> str:
    standalone = (
        f" {vocabulary.standalone_words} ligne(s) sans « => » : sans effet."
        if vocabulary.standalone_words > 0
        else ""
    )
    if saved:
        return (
            f"Mots enregistrés : {len(vocabulary.replacements)} remplacement(s), "
            f"appliqué(s) à la prochaine dictée et à « Retranscrire »."
            + standalone
        )
    if vocabulary.is_empty:
        return "Aucun remplacement configuré."
    return f"{len(vocabulary.replacements)} remplacement(s) actif(s)." + standalone


class VocabularyStore:
    """One small private text file, written atomically; the text is kept as typed so the user finds it unchanged."""

    def __init__(self, path: Path):
        self.path = path
        self._lock = threading.Lock()

    def read(self) -> str:
        with self._lock:
            if not self.path.is_file():
                return ""
            return self.path.read_text(encoding="utf-8")[:MAX_TEXT_CHARS]

    def write(self, text: str) -> str:
        content = text[:MAX_TEXT_CHARS]
        with self._lock:
            private_dir(self.path.parent)
            atomic_write(self.path, content.encode("utf-8"))
        return content

    def load(self) -> Vocabulary:
        try:
            return Vocabulary.parse(self.read())
        except (OSError, UnicodeError):
            return Vocabulary.EMPTY
