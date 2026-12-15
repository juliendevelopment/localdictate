"""Bottom-center dictation bubble and live subtitle overlay.

Never steals keyboard focus or pointer clicks from the target window:
- On compositors supporting ``zwlr_layer_shell_v1`` (KDE Plasma, Sway, Hyprland…) when ``gtk4-layer-shell`` is
  installed, uses an ``OVERLAY`` layer surface with ``KeyboardMode.NONE`` and an empty input region.
- Otherwise (GNOME on Wayland via Xwayland, or X11), uses an X11 ``override_redirect`` ARGB surface positioned at the
  bottom center of the active monitor with an empty input region.
- Never falls back to a normal Wayland toplevel, which would steal focus and break Ctrl+V pasting.
"""
from __future__ import annotations

import ctypes
import math
import os
import warnings
from typing import Callable

from .controller import Snapshot, State

WINDOW_WIDTH = 620
WINDOW_HEIGHT = 152
BOTTOM_MARGIN = 32
WARN_AT_SECONDS = 14 * 60
LIMIT_SECONDS = 15 * 60
SUBTITLE_MAX_CHARS = 140
BAR_COUNT = 13

# Bell-shaped envelope so the center bars move most, tapering towards the ends of the pill.
_BELL = tuple(0.32 + 0.68 * math.cos((i - (BAR_COUNT - 1) / 2) / ((BAR_COUNT - 1) / 2) * (math.pi / 2)) ** 1.4
              for i in range(BAR_COUNT))


def tail_words(text: str, limit: int) -> tuple[bool, str]:
    """Keeps at most ``limit`` trailing characters on a word boundary; returns ``(truncated, tail)``."""
    clean = " ".join(text.split())
    if len(clean) <= limit:
        return False, clean
    if limit <= 0:
        return bool(clean), ""
    cut = clean[len(clean) - limit:]
    space = cut.find(" ")
    if 0 <= space < len(cut) - 1:
        cut = cut[space + 1:]
    return True, cut


def split_subtitle(confirmed: str, partial: str, max_chars: int = SUBTITLE_MAX_CHARS) -> tuple[bool, str, str]:
    """Splits ``(confirmed, partial)`` into ``(truncated, visible_confirmed, visible_partial)`` within ``max_chars``."""
    confirmed_clean = " ".join(confirmed.split())
    partial_clean = " ".join(partial.split())
    if not confirmed_clean and not partial_clean:
        return False, "", ""
    if not partial_clean:
        truncated, vis_confirmed = tail_words(confirmed_clean, max_chars)
        return truncated, vis_confirmed, ""
    if not confirmed_clean:
        if partial_clean.startswith("… ") or partial_clean == "…":
            body = partial_clean[1:].lstrip()
            if not body:
                return False, "", ""
            _, vis_partial = tail_words(body, max_chars)
            return True, "", vis_partial
        truncated, vis_partial = tail_words(partial_clean, max_chars)
        return truncated, "", vis_partial
    if len(partial_clean) >= max_chars:
        _, vis_partial = tail_words(partial_clean, max_chars)
        return True, "", vis_partial
    budget = max_chars - len(partial_clean) - 1
    if budget <= 8:
        return True, "", partial_clean
    truncated, vis_confirmed = tail_words(confirmed_clean, budget)
    if not vis_confirmed:
        return True, "", partial_clean
    return truncated, vis_confirmed, partial_clean


class WaveAnimator:
    """Pure state machine for the 13 waveform bars (testable without GTK)."""

    def __init__(self, count: int = BAR_COUNT):
        self.count = count
        self.bars = [0.0] * count
        self.envelope = 0.0
        self.phase = 0.0

    def reset(self) -> None:
        self.bars = [0.0] * self.count
        self.envelope = 0.0
        self.phase = 0.0

    def step(self, level: float, mode: str, dt: float = 1 / 30) -> list[float]:
        self.phase += dt * 7.5
        if mode == "processing":
            for i in range(self.count):
                wave = 0.5 + 0.5 * math.sin(self.phase * 0.9 - i * 0.55)
                target = (0.12 + 0.36 * wave) * _BELL[i % len(_BELL)]
                self.bars[i] += (target - self.bars[i]) * 0.35
            return self.bars

        voiced = min(1.0, math.sqrt(max(0.0, level) * 5.0))
        rate = 0.58 if voiced > self.envelope else 0.22
        self.envelope += (voiced - self.envelope) * rate
        if self.envelope < 0.025:
            for i in range(self.count):
                self.bars[i] *= 0.65
            return self.bars

        for i in range(self.count):
            ripple = (0.62
                      + 0.24 * math.sin(self.phase * 1.15 + i * 0.72)
                      + 0.14 * math.sin(self.phase * 1.9 - i * 0.48))
            target = min(1.0, self.envelope * _BELL[i % len(_BELL)] * ripple * 1.2)
            smoothing = 0.55 if target > self.bars[i] else 0.30
            self.bars[i] += (target - self.bars[i]) * smoothing
        return self.bars


# Native X11 / Cairo helpers (loaded lazily from libraries already linked by GTK 4) ---------------------------

class _XSetWindowAttributes(ctypes.Structure):
    _fields_ = [
        ("background_pixmap", ctypes.c_ulong), ("background_pixel", ctypes.c_ulong),
        ("border_pixmap", ctypes.c_ulong), ("border_pixel", ctypes.c_ulong),
        ("bit_gravity", ctypes.c_int), ("win_gravity", ctypes.c_int),
        ("backing_store", ctypes.c_int), ("backing_planes", ctypes.c_ulong),
        ("backing_pixel", ctypes.c_ulong), ("save_under", ctypes.c_int),
        ("event_mask", ctypes.c_long), ("do_not_propagate_mask", ctypes.c_long),
        ("override_redirect", ctypes.c_int), ("colormap", ctypes.c_ulong), ("cursor", ctypes.c_ulong),
    ]


class _XWindowAttributes(ctypes.Structure):
    _fields_ = [
        ("x", ctypes.c_int), ("y", ctypes.c_int),
        ("width", ctypes.c_int), ("height", ctypes.c_int),
        ("border_width", ctypes.c_int), ("depth", ctypes.c_int),
        ("visual", ctypes.c_void_p), ("root", ctypes.c_ulong),
        ("c_class", ctypes.c_int), ("bit_gravity", ctypes.c_int),
        ("win_gravity", ctypes.c_int), ("backing_store", ctypes.c_int),
        ("backing_planes", ctypes.c_ulong), ("backing_pixel", ctypes.c_ulong),
        ("save_under", ctypes.c_int), ("colormap", ctypes.c_ulong),
        ("map_installed", ctypes.c_int), ("map_state", ctypes.c_int),
        ("all_event_masks", ctypes.c_long), ("your_event_mask", ctypes.c_long),
        ("do_not_propagate_mask", ctypes.c_long), ("override_redirect", ctypes.c_int),
        ("screen", ctypes.c_void_p),
    ]


_CW_OVERRIDE_REDIRECT = 1 << 9


class _NativeBridge:
    """Thin ctypes wrapper around libgtk-4, libcairo and libX11 without requiring pycairo."""

    def __init__(self) -> None:
        ctypes.pythonapi.PyCapsule_GetPointer.restype = ctypes.c_void_p
        ctypes.pythonapi.PyCapsule_GetPointer.argtypes = [ctypes.py_object, ctypes.c_char_p]
        self.gtk = ctypes.CDLL("libgtk-4.so.1")
        self.cairo = ctypes.CDLL("libcairo.so.2")
        self.cairo.cairo_region_create.restype = ctypes.c_void_p
        self.cairo.cairo_region_destroy.argtypes = [ctypes.c_void_p]
        self.gtk.gdk_surface_set_input_region.argtypes = [ctypes.c_void_p, ctypes.c_void_p]

        self.x11 = None
        try:
            x11 = ctypes.CDLL("libX11.so.6")
            self.gtk.gdk_x11_display_get_xdisplay.restype = ctypes.c_void_p
            self.gtk.gdk_x11_display_get_xdisplay.argtypes = [ctypes.c_void_p]
            self.gtk.gdk_x11_surface_get_xid.restype = ctypes.c_ulong
            self.gtk.gdk_x11_surface_get_xid.argtypes = [ctypes.c_void_p]
            x11.XDefaultRootWindow.restype = ctypes.c_ulong
            x11.XDefaultRootWindow.argtypes = [ctypes.c_void_p]
            x11.XChangeWindowAttributes.argtypes = [
                ctypes.c_void_p, ctypes.c_ulong, ctypes.c_ulong, ctypes.POINTER(_XSetWindowAttributes)]
            x11.XGetWindowAttributes.argtypes = [
                ctypes.c_void_p, ctypes.c_ulong, ctypes.POINTER(_XWindowAttributes)]
            x11.XMoveWindow.argtypes = [ctypes.c_void_p, ctypes.c_ulong, ctypes.c_int, ctypes.c_int]
            x11.XRaiseWindow.argtypes = [ctypes.c_void_p, ctypes.c_ulong]
            x11.XQueryPointer.argtypes = [
                ctypes.c_void_p, ctypes.c_ulong,
                ctypes.POINTER(ctypes.c_ulong), ctypes.POINTER(ctypes.c_ulong),
                ctypes.POINTER(ctypes.c_int), ctypes.POINTER(ctypes.c_int),
                ctypes.POINTER(ctypes.c_int), ctypes.POINTER(ctypes.c_int),
                ctypes.POINTER(ctypes.c_uint),
            ]
            x11.XFlush.argtypes = [ctypes.c_void_p]
            self.x11 = x11
        except (OSError, AttributeError):
            self.x11 = None

    @staticmethod
    def ptr(gobj) -> int:
        return ctypes.pythonapi.PyCapsule_GetPointer(gobj.__gpointer__, None)

    def clear_input_region(self, surface) -> None:
        region = self.cairo.cairo_region_create()
        try:
            self.gtk.gdk_surface_set_input_region(self.ptr(surface), region)
        finally:
            self.cairo.cairo_region_destroy(region)

    def pointer_position(self, raw_display: int) -> tuple[int, int] | None:
        if self.x11 is None:
            return None
        root = self.x11.XDefaultRootWindow(raw_display)
        root_ret, child_ret = ctypes.c_ulong(), ctypes.c_ulong()
        rx, ry, wx, wy = ctypes.c_int(), ctypes.c_int(), ctypes.c_int(), ctypes.c_int()
        mask = ctypes.c_uint()
        if self.x11.XQueryPointer(raw_display, root, ctypes.byref(root_ret), ctypes.byref(child_ret),
                                  ctypes.byref(rx), ctypes.byref(ry), ctypes.byref(wx), ctypes.byref(wy),
                                  ctypes.byref(mask)):
            return rx.value, ry.value
        return None

    def configure_x11_overlay(self, display, surface, bottom_margin: int = BOTTOM_MARGIN) -> None:
        if self.x11 is None:
            return
        raw_display = self.gtk.gdk_x11_display_get_xdisplay(self.ptr(display))
        xid = self.gtk.gdk_x11_surface_get_xid(self.ptr(surface))
        if not raw_display or not xid:
            return
        attrs = _XSetWindowAttributes(override_redirect=1)
        self.x11.XChangeWindowAttributes(raw_display, xid, _CW_OVERRIDE_REDIRECT, ctypes.byref(attrs))

        wa = _XWindowAttributes()
        self.x11.XGetWindowAttributes(raw_display, xid, ctypes.byref(wa))
        scale = max(1, surface.get_scale_factor())
        win_w = wa.width if wa.width > 0 else WINDOW_WIDTH * scale
        win_h = wa.height if wa.height > 0 else WINDOW_HEIGHT * scale

        mx, my, mw, mh = self._monitor_bounds(display, raw_display, scale)
        x = mx + (mw - win_w) // 2
        y = my + mh - win_h - bottom_margin * scale
        self.x11.XMoveWindow(raw_display, xid, x, y)
        self.x11.XRaiseWindow(raw_display, xid)
        self.clear_input_region(surface)
        self.x11.XFlush(raw_display)

    def _monitor_bounds(self, display, raw_display: int, fallback_scale: int) -> tuple[int, int, int, int]:
        monitors = display.get_monitors()
        count = monitors.get_n_items() if monitors is not None else 0
        pointer = self.pointer_position(raw_display)
        chosen = None
        for index in range(count):
            monitor = monitors.get_item(index)
            geom = monitor.get_geometry()
            scale = max(1, monitor.get_scale_factor())
            rect = (geom.x * scale, geom.y * scale, geom.width * scale, geom.height * scale)
            if chosen is None:
                chosen = rect
            if pointer is not None:
                px, py = pointer
                if rect[0] <= px < rect[0] + rect[2] and rect[1] <= py < rect[1] + rect[3]:
                    return rect
        if chosen is not None:
            return chosen
        return 0, 0, 1920 * fallback_scale, 1080 * fallback_scale


_CSS = """
window.ld-bubble-window {
    background: transparent;
    box-shadow: none;
    border: none;
}
.ld-subtitle-card {
    background-color: rgba(17, 18, 23, 0.88);
    border: 1px solid rgba(255, 255, 255, 0.14);
    border-radius: 14px;
    padding: 8px 16px;
    box-shadow: 0 4px 14px rgba(0, 0, 0, 0.34);
}
.ld-subtitle-label {
    color: #F4F4F6;
    font-size: 14.5px;
    font-weight: 500;
}
.ld-pill {
    background-color: rgba(17, 18, 23, 0.92);
    border: 1px solid rgba(255, 255, 255, 0.15);
    border-radius: 999px;
    padding: 6px 14px;
    min-height: 24px;
    box-shadow: 0 5px 16px rgba(0, 0, 0, 0.38);
}
.ld-pill-warning {
    background-color: rgba(172, 38, 34, 0.94);
    border-color: rgba(255, 210, 205, 0.32);
}
.ld-dot {
    min-width: 8px;
    min-height: 8px;
    border-radius: 999px;
    background-color: #FF5A52;
}
.ld-dot-processing {
    background-color: #F5A524;
}
.ld-pill-warning .ld-dot {
    background-color: #FFFFFF;
}
.ld-timer {
    color: rgba(244, 244, 246, 0.72);
    font-size: 11.5px;
    font-weight: 600;
    font-variant-numeric: tabular-nums;
}
.ld-pill-warning .ld-timer {
    color: #FFFFFF;
}
"""


def preload_layer_shell() -> None:
    """Loads ``libgtk4-layer-shell`` before GTK initializes Wayland, when installed on the system."""
    if not os.environ.get("WAYLAND_DISPLAY"):
        return
    try:
        ctypes.CDLL("libgtk4-layer-shell.so.0", ctypes.RTLD_GLOBAL)
    except OSError:
        pass


class DictationBubble:
    """Manages the floating bottom-center dictation pill and live subtitle card."""

    def __init__(self, level_source: Callable[[], float], show_subtitles: Callable[[], bool]):
        import gi

        gi.require_version("Gtk", "4.0")
        gi.require_version("Gdk", "4.0")
        gi.require_version("Graphene", "1.0")
        gi.require_version("Gsk", "4.0")
        from gi.repository import Gdk, GLib, Graphene, Gsk, Gtk, Pango

        self._Gtk = Gtk
        self._Gdk = Gdk
        self._GLib = GLib
        self._Graphene = Graphene
        self._Gsk = Gsk
        self._Pango = Pango
        self._level_source = level_source
        self._show_subtitles = show_subtitles
        self._animator = WaveAnimator()
        self._bridge: _NativeBridge | None = None
        self._layer_shell = None
        self.backend: str | None = None
        self.display = None
        self.window = None
        self._tick_id: int | None = None
        self._mode = "idle"
        self._shown_markup = ""
        self._warned = False

        self._init_backend()
        if self.display is not None:
            self._build_ui()

    @property
    def available(self) -> bool:
        return self.window is not None

    def _init_backend(self) -> None:
        Gdk = self._Gdk
        default = Gdk.Display.get_default()
        if default is None:
            return
        try:
            self._bridge = _NativeBridge()
        except OSError:
            self._bridge = None

        name = type(default).__name__
        if "Wayland" in name:
            try:
                import gi

                gi.require_version("Gtk4LayerShell", "1.0")
                from gi.repository import Gtk4LayerShell

                if Gtk4LayerShell.is_supported():
                    self._layer_shell = Gtk4LayerShell
                    self.display = default
                    self.backend = "layer-shell"
                    return
            except (ImportError, ValueError):
                pass

        if "X11" in name and self._bridge is not None and self._bridge.x11 is not None:
            self.display = default
            self.backend = "x11"
            return

        x11_name = os.environ.get("DISPLAY")
        if x11_name and self._bridge is not None and self._bridge.x11 is not None:
            for existing in Gdk.DisplayManager.get().list_displays():
                if "X11" in type(existing).__name__:
                    self.display = existing
                    self.backend = "xwayland" if "Wayland" in name else "x11"
                    return
            try:
                import gi

                gi.require_version("GdkX11", "4.0")
                from gi.repository import GdkX11

                with warnings.catch_warnings():
                    warnings.simplefilter("ignore", DeprecationWarning)
                    opened = GdkX11.X11Display.open(x11_name)
                if opened is not None:
                    self.display = opened
                    self.backend = "xwayland" if "Wayland" in name else "x11"
            except (ImportError, ValueError):
                pass

    def _build_ui(self) -> None:
        Gtk, Gdk, Graphene, Gsk, Pango = self._Gtk, self._Gdk, self._Graphene, self._Gsk, self._Pango

        provider = Gtk.CssProvider()
        provider.load_from_string(_CSS)
        Gtk.StyleContext.add_provider_for_display(
            self.display, provider, Gtk.STYLE_PROVIDER_PRIORITY_APPLICATION)

        animator = self._animator

        class _WaveWidget(Gtk.Widget):
            def __init__(self) -> None:
                super().__init__()
                self.set_size_request(86, 22)
                self.set_valign(Gtk.Align.CENTER)

            def do_snapshot(self, snapshot) -> None:
                width = self.get_width()
                height = self.get_height()
                if width <= 0 or height <= 0:
                    return
                rgba = Gdk.RGBA()
                rgba.parse("#F4F4F6")
                bars = animator.bars
                bar_w = 3.0
                gap = 3.5
                total = len(bars) * bar_w + (len(bars) - 1) * gap
                x = (width - total) / 2.0
                mid = height / 2.0
                max_half = height * 0.44
                rect = Graphene.Rect()
                rounded = Gsk.RoundedRect()
                for value in bars:
                    half = max(bar_w / 2.0, value * max_half)
                    rect.init(x, mid - half, bar_w, half * 2.0)
                    rounded.init_from_rect(rect, bar_w / 2.0)
                    snapshot.push_rounded_clip(rounded)
                    snapshot.append_color(rgba, rect)
                    snapshot.pop()
                    x += bar_w + gap

        window = Gtk.Window(
            display=self.display, decorated=False, resizable=False,
            can_focus=False, focus_on_click=False, title="LocalDictate")
        window.add_css_class("ld-bubble-window")
        window.set_default_size(WINDOW_WIDTH, WINDOW_HEIGHT)

        if self.backend == "layer-shell" and self._layer_shell is not None:
            ls = self._layer_shell
            ls.init_for_window(window)
            ls.set_namespace(window, "localdictate")
            ls.set_layer(window, ls.Layer.OVERLAY)
            ls.set_anchor(window, ls.Edge.BOTTOM, True)
            ls.set_margin(window, ls.Edge.BOTTOM, BOTTOM_MARGIN)
            ls.set_exclusive_zone(window, 0)
            ls.set_keyboard_mode(window, ls.KeyboardMode.NONE)

        outer = Gtk.Box(
            orientation=Gtk.Orientation.VERTICAL, spacing=8,
            valign=Gtk.Align.END, halign=Gtk.Align.CENTER,
            margin_top=6, margin_bottom=10, margin_start=16, margin_end=16)

        subtitle_card = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, halign=Gtk.Align.CENTER, visible=False)
        subtitle_card.add_css_class("ld-subtitle-card")
        subtitle_label = Gtk.Label(
            wrap=True, wrap_mode=Pango.WrapMode.WORD_CHAR, justify=Gtk.Justification.CENTER,
            max_width_chars=52, lines=3, ellipsize=Pango.EllipsizeMode.START)
        subtitle_label.add_css_class("ld-subtitle-label")
        subtitle_card.append(subtitle_label)

        pill = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=10, halign=Gtk.Align.CENTER, valign=Gtk.Align.CENTER)
        pill.add_css_class("ld-pill")
        dot = Gtk.Box(valign=Gtk.Align.CENTER)
        dot.add_css_class("ld-dot")
        wave = _WaveWidget()
        timer = Gtk.Label(label="0:00", valign=Gtk.Align.CENTER)
        timer.add_css_class("ld-timer")
        pill.append(dot)
        pill.append(wave)
        pill.append(timer)

        outer.append(subtitle_card)
        outer.append(pill)
        window.set_child(outer)

        window.connect("realize", self._on_surface_ready)
        window.connect("map", self._on_surface_ready)

        self.window = window
        self.subtitle_card = subtitle_card
        self.subtitle_label = subtitle_label
        self.pill = pill
        self.dot = dot
        self.wave = wave
        self.timer = timer

    def _on_surface_ready(self, window) -> None:
        surface = window.get_surface()
        if surface is None or self._bridge is None:
            return
        if self.backend in ("x11", "xwayland"):
            self._bridge.configure_x11_overlay(self.display, surface)
        else:
            self._bridge.clear_input_region(surface)

    def update(self, snapshot: Snapshot) -> None:
        if self.window is None:
            return
        state = snapshot.state
        if state not in (State.RECORDING, State.PROCESSING):
            self.hide()
            return

        processing = state == State.PROCESSING or snapshot.stopping
        new_mode = "processing" if processing else "recording"
        if new_mode != self._mode:
            if self._mode == "idle":
                self._animator.reset()
            self._mode = new_mode
            if new_mode == "processing":
                self.dot.add_css_class("ld-dot-processing")
            else:
                self.dot.remove_css_class("ld-dot-processing")

        warning = state == State.RECORDING and not snapshot.stopping and snapshot.seconds >= WARN_AT_SECONDS
        if warning != self._warned:
            self._warned = warning
            if warning:
                self.pill.add_css_class("ld-pill-warning")
            else:
                self.pill.remove_css_class("ld-pill-warning")

        if processing:
            self.timer.set_text("…")
        elif warning:
            rem = max(0, LIMIT_SECONDS - snapshot.seconds)
            self.timer.set_text(f"−{rem // 60}:{rem % 60:02d}")
        else:
            self.timer.set_text(f"{snapshot.seconds // 60}:{snapshot.seconds % 60:02d}")

        self._update_subtitle(snapshot.text, snapshot.partial)
        self._ensure_visible()

    def _update_subtitle(self, confirmed: str, partial: str) -> None:
        if not self._show_subtitles():
            self.subtitle_card.set_visible(False)
            self._shown_markup = ""
            return
        truncated, vis_confirmed, vis_partial = split_subtitle(confirmed, partial)
        if not vis_confirmed and not vis_partial:
            self.subtitle_card.set_visible(False)
            self._shown_markup = ""
            return
        escape = self._GLib.markup_escape_text
        parts = []
        if truncated:
            parts.append("<span foreground='#8E90A0'>… </span>")
        if vis_confirmed:
            parts.append(escape(vis_confirmed))
        if vis_partial:
            if vis_confirmed:
                parts.append(" ")
            parts.append(f"<span foreground='#A9ABB8'>{escape(vis_partial)}</span>")
        markup = "".join(parts)
        if markup != self._shown_markup:
            self._shown_markup = markup
            self.subtitle_label.set_markup(markup)
        self.subtitle_card.set_visible(True)

    def _ensure_visible(self) -> None:
        if not self.window.get_visible():
            self.window.set_visible(True)
        if self._tick_id is None:
            self._tick_id = self._GLib.timeout_add(33, self._tick)

    def _tick(self) -> bool:
        if self.window is None or not self.window.get_visible() or self._mode == "idle":
            self._tick_id = None
            return False
        level = self._level_source() if self._mode == "recording" else 0.0
        self._animator.step(level, self._mode)
        self.wave.queue_draw()
        return True

    def hide(self) -> None:
        self._mode = "idle"
        self._shown_markup = ""
        if self._tick_id is not None:
            self._GLib.source_remove(self._tick_id)
            self._tick_id = None
        if self.window is not None and self.window.get_visible():
            self.subtitle_card.set_visible(False)
            self.window.set_visible(False)

    def close(self) -> None:
        self.hide()
        window, self.window = self.window, None
        if window is not None:
            window.destroy()
        self.display = None
