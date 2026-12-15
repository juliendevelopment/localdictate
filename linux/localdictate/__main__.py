"""CLI entrypoint with a fast D-Bus path for toggle/cancel/quit when an instance is already running."""
from __future__ import annotations

import sys

from .paths import APP_ID

FAST_ACTIONS = {
    "--toggle": "toggle",
    "-t": "toggle",
    "--cancel": "cancel",
    "-c": "cancel",
    "--quit": "quit",
    "-q": "quit",
}


def forward_running_action(argv: list[str], address: str | None = None, app_id: str = APP_ID) -> bool:
    """Forwards a single control flag directly to the running GApplication without importing GTK or numpy."""
    if len(argv) != 2 or argv[1] not in FAST_ACTIONS:
        return False
    from gi.repository import Gio, GLib

    conn = None
    try:
        bus_address = address or Gio.dbus_address_get_for_bus_sync(Gio.BusType.SESSION, None)
        if not bus_address:
            return False
        flags = Gio.DBusConnectionFlags.AUTHENTICATION_CLIENT | Gio.DBusConnectionFlags.MESSAGE_BUS_CONNECTION
        conn = Gio.DBusConnection.new_for_address_sync(bus_address, flags, None, None)
        object_path = "/" + app_id.replace(".", "/")
        conn.call_sync(
            app_id,
            object_path,
            "org.gtk.Actions",
            "Activate",
            GLib.Variant("(sava{sv})", (FAST_ACTIONS[argv[1]], [], {})),
            None,
            Gio.DBusCallFlags.NO_AUTO_START,
            2000,
            None,
        )
        return True
    except (GLib.Error, OSError):
        return False
    finally:
        if conn is not None:
            try:
                conn.close_sync(None)
            except GLib.Error:
                pass


def run(argv: list[str] | None = None) -> int:
    args = sys.argv if argv is None else argv
    if forward_running_action(args):
        return 0
    from .app import main

    return main(args)


if __name__ == "__main__":
    sys.exit(run())
