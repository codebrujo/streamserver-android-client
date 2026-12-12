"""Announces a release in an XMPP group chat: a message with the notes, then the APK.

Usage: announce_release.py VERSION APK NOTES_FILE
Reads XMPP_JID, XMPP_PASSWORD and XMPP_ROOM from the environment, and APP_NAME
(put before the version when set). Same script as in codebrujo/conversationsA.
"""

import asyncio
import logging
import os
import sys
from pathlib import Path

import slixmpp

TIMEOUT = 120


class Announcer(slixmpp.ClientXMPP):
    def __init__(self, jid, password, room, text, apk):
        super().__init__(jid, password)
        self.room = slixmpp.JID(room)
        self.text = text
        self.apk = apk
        self.done = asyncio.get_event_loop().create_future()
        for plugin in ("xep_0030", "xep_0045", "xep_0066", "xep_0199", "xep_0363"):
            self.register_plugin(plugin)
        self.add_event_handler("session_start", self.on_session_start)
        self.add_event_handler("failed_auth", lambda _: self.fail("authentication failed"))

    def fail(self, reason):
        if not self.done.done():
            self.done.set_exception(RuntimeError(reason))

    async def on_session_start(self, _):
        try:
            self.send_presence()
            await self["xep_0045"].join_muc_wait(
                self.room, self.boundjid.user, maxstanzas=0, timeout=TIMEOUT
            )
            self.send_message(mto=self.room, mbody=self.text, mtype="groupchat")
            url = await self["xep_0363"].upload_file(
                self.apk,
                content_type="application/vnd.android.package-archive",
                timeout=TIMEOUT,
            )
            message = self.make_message(mto=self.room, mbody=url, mtype="groupchat")
            # makes clients show the link as a file
            message["oob"]["url"] = url
            message.send()
            # the server answers the ping only after it has processed the messages before it
            await self["xep_0199"].ping(self.boundjid.domain, timeout=TIMEOUT)
            self["xep_0045"].leave_muc(self.room, self.boundjid.user)
            if not self.done.done():
                self.done.set_result(url)
        except Exception as e:  # noqa: BLE001 - report every failure
            self.fail(f"{type(e).__name__}: {e}")


async def main():
    version, apk, notes_file = sys.argv[1:4]
    notes = Path(notes_file).read_text(encoding="utf-8").strip()
    app = os.environ.get("APP_NAME", "").strip()
    text = f"Выпущена новая версия {app + ' ' if app else ''}{version}:"
    if notes:
        text += "\n" + notes
    client = Announcer(
        os.environ["XMPP_JID"],
        os.environ["XMPP_PASSWORD"],
        os.environ["XMPP_ROOM"],
        text,
        Path(apk),
    )
    client.connect()
    try:
        url = await asyncio.wait_for(client.done, TIMEOUT * 3)
        print(f"announced {version}, APK at {url}")
    finally:
        client.disconnect()


if __name__ == "__main__":
    logging.basicConfig(level=logging.WARNING, format="%(levelname)s %(message)s")
    asyncio.run(main())
