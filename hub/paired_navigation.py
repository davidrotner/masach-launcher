"""Optional private Android TV remote for an explicitly paired device."""
import asyncio
import json
import time

KEYS = {"nav.left": "DPAD_LEFT", "nav.right": "DPAD_RIGHT",
        "nav.up": "DPAD_UP", "nav.down": "DPAD_DOWN", "select": "DPAD_CENTER"}


class PairedNavigation:
    def __init__(self, hub, device_id, remote):
        self.hub = hub
        self.device_id = device_id
        self.remote = remote
        self.connected = None
        self.lost = asyncio.Event()
        remote.add_is_available_updated_callback(self.availability)

    def availability(self, available):
        if not available:
            self.connected = None
            self.lost.set()

    def eligible(self, conn):
        if conn is None or self.hub._connection_online(self.device_id) is not conn:
            return False
        row = self.hub.store.fetchone("SELECT state_json FROM devices WHERE id=?", (self.device_id,))
        state = json.loads(row["state_json"])
        control = state.get("remote") or {}
        return (state.get("foreground") == "external_app"
                and control.get("status") == "active"
                and control.get("acceptingCommands") is True
                and not (state.get("localApproval") or {}).get("active")
                and not state.get("localField"))

    async def run(self):
        # Connect only while the paired TV reports an eligible external app.
        # No key is queued during connection setup or reconnection.
        while True:
            conn = self.hub.connections.get(self.device_id)
            if not self.eligible(conn):
                await asyncio.sleep(.5)
                continue
            self.lost.clear()
            try:
                await asyncio.wait_for(self.remote.async_connect(), 5)
                self.remote.keep_reconnecting()
                if not self.lost.is_set():
                    self.connected = conn
                while not self.lost.is_set() and self.eligible(conn):
                    await asyncio.sleep(.5)
            except Exception:
                self.connected = None
            finally:
                self.connected = None
                self.remote.disconnect()
            await asyncio.sleep(1)

    def send(self, conn, cmd):
        if (self.connected is not conn or cmd.device_id != self.device_id
                or cmd.role != "room_owner" or cmd.action not in KEYS
                or not self.eligible(conn)
                or not self.hub._grant_is_active_owner(cmd.grant_id, self.device_id,
                                                       conn.room_id, "remote.control")
                or self.remote.current_app != "com.google.android.youtube.tv"
                or time.monotonic() >= cmd.expires_mono):
            return False
        try:
            self.remote.send_key_command(KEYS[cmd.action])
        except Exception:
            self.availability(False)
            return False
        return True
