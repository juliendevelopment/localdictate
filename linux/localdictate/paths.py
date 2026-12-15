"""Private locations. Everything lives under the user's XDG directories with 0700 permissions."""
from __future__ import annotations

import os
import shutil
from pathlib import Path

APP_ID = "be.arte.LocalDictate"


def desktop_quote(arg: str) -> str:
    """Quotes an Exec argument according to the Freedesktop Desktop Entry Specification."""
    if arg and all(char.isalnum() or char in "/._-+" for char in arg):
        return arg
    escaped = arg.replace("\\", "\\\\").replace('"', '\\"').replace("`", "\\`").replace("$", "\\$")
    return f'"{escaped}"'


def localdictate_executable(which=shutil.which, home: Path | None = None) -> str:
    """Resolves an absolute path to the ``localdictate`` launcher for systemd/XDG autostart."""
    found = which("localdictate")
    if found:
        return os.path.abspath(found)
    candidate = (home or Path.home()) / ".local" / "bin" / "localdictate"
    if candidate.is_file() and os.access(candidate, os.X_OK):
        return str(candidate)
    return "localdictate"


def autostart_path() -> Path:
    return _xdg("XDG_CONFIG_HOME", ".config") / "autostart" / f"{APP_ID}.desktop"


def set_autostart(enabled: bool, executable: str | None = None) -> None:
    path = autostart_path()
    if enabled:
        path.parent.mkdir(parents=True, exist_ok=True)
        cmd = desktop_quote(executable or localdictate_executable())
        path.write_text(
            "[Desktop Entry]\n"
            "Type=Application\n"
            "Name=LocalDictate\n"
            "Comment=Dictée locale au raccourci clavier, collée au curseur\n"
            f"Exec={cmd} --background\n"
            f"Icon={APP_ID}\n"
            "Terminal=false\n"
            "StartupNotify=false\n"
            "X-GNOME-Autostart-enabled=true\n",
            encoding="utf-8",
        )
    else:
        path.unlink(missing_ok=True)


def render_desktop_entry(template: str, executable: str) -> str:
    """Rewrites relative ``Exec=localdictate...`` lines to an absolute quoted launcher path."""
    quoted = desktop_quote(executable)
    lines = []
    for line in template.splitlines(keepends=True):
        stripped = line.rstrip("\r\n")
        ending = line[len(stripped):]
        if stripped == "Exec=localdictate":
            lines.append(f"Exec={quoted}{ending}")
        elif stripped.startswith("Exec=localdictate "):
            lines.append(f"Exec={quoted}{stripped[len('Exec=localdictate'):]}{ending}")
        else:
            lines.append(line)
    return "".join(lines)


def _xdg(variable: str, default: str) -> Path:
    value = os.environ.get(variable)
    return Path(value) if value and os.path.isabs(value) else Path.home() / default


def private_dir(path: Path) -> Path:
    path.mkdir(parents=True, exist_ok=True, mode=0o700)
    os.chmod(path, 0o700)
    return path


def data_dir() -> Path:
    override = os.environ.get("LOCALDICTATE_DATA_DIR")
    return private_dir(Path(override) if override else _xdg("XDG_DATA_HOME", ".local/share") / "localdictate")


def config_dir() -> Path:
    override = os.environ.get("LOCALDICTATE_CONFIG_DIR")
    return private_dir(Path(override) if override else _xdg("XDG_CONFIG_HOME", ".config") / "localdictate")


def atomic_write(path: Path, data: bytes) -> None:
    """Write, sync, then rename over the target, so a reader sees the old or the new content, never half."""
    temporary = path.with_name(path.name + ".tmp")
    fd = os.open(temporary, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    try:
        with os.fdopen(fd, "wb") as file:
            file.write(data)
            file.flush()
            os.fsync(file.fileno())
        os.replace(temporary, path)
    except BaseException:
        try:
            os.unlink(temporary)
        except FileNotFoundError:
            pass
        raise
    try:
        directory = os.open(path.parent, os.O_RDONLY)
        try:
            os.fsync(directory)
        finally:
            os.close(directory)
    except OSError:
        pass
