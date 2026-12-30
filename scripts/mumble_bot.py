#!/usr/bin/env python3
# Copyright (C) 2026 Brian Zhu
#
# This program is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.
#
# This program is distributed in the hope that it will be useful,
# but WITHOUT ANY WARRANTY; without even the implied warranty of
# MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
# GNU General Public License for more details.
#
# You should have received a copy of the GNU General Public License
# along with this program.  If not, see <https://www.gnu.org/licenses/>.
"""
scripts/mumble_bot.py: Connect scripted users to the emulator's Mumble server.

Start the server with scripts/emulator.py. For longer scenarios, import Bot
from a Python script instead of using the command line.
"""

import argparse
import socket
import ssl
import struct
import threading
import time

from emulator import MUMBLE_PORT

# Message types and field numbers are from Mumble.proto.
VERSION, AUTHENTICATE, SERVER_SYNC, TEXT_MESSAGE = 0, 2, 5, 11


def varint(number: int) -> bytes:
    encoded = b""
    while number > 0x7F:
        encoded += bytes([number & 0x7F | 0x80])
        number >>= 7
    return encoded + bytes([number])


def int_field(field: int, value: int) -> bytes:
    return varint(field << 3) + varint(value)


def text_field(field: int, value: str) -> bytes:
    data = value.encode()
    return varint(field << 3 | 2) + varint(len(data)) + data


class Bot:
    """A user in the root channel, who can write but neither talks nor listens."""

    def __init__(self, name: str) -> None:
        # The server has a self-signed certificate and is on this machine.
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        context.check_hostname = False
        context.verify_mode = ssl.CERT_NONE
        self._socket = context.wrap_socket(
            socket.create_connection(("127.0.0.1", MUMBLE_PORT), timeout=10))
        self._socket.settimeout(None)
        self._synced = threading.Event()
        self._send(VERSION, int_field(1, 1 << 16 | 5 << 8) + text_field(3, "bot"))
        self._send(AUTHENTICATE, text_field(1, name) + int_field(5, 1))
        threading.Thread(target=self._read, daemon=True).start()
        if not self._synced.wait(10):
            raise ConnectionError(f"The server did not accept {name}")

    def _send(self, kind: int, payload: bytes) -> None:
        self._socket.sendall(struct.pack(">HI", kind, len(payload)) + payload)

    def _read(self) -> None:
        try:
            stream = self._socket.makefile("rb")
            while len(header := stream.read(6)) == 6:
                kind, length = struct.unpack(">HI", header)
                stream.read(length)
                if kind == SERVER_SYNC:
                    self._synced.set()
        except (OSError, ValueError):
            pass  # Closed by either side.

    def say(self, message: str) -> None:
        """Send a message to the root channel."""
        self._send(TEXT_MESSAGE, int_field(3, 0) + text_field(5, message))

    def close(self) -> None:
        self._socket.shutdown(socket.SHUT_RDWR)
        self._socket.close()


def main() -> None:
    parser = argparse.ArgumentParser(
        prog="./scripts/mumble_bot.py",
        description="Connect a user, send messages to the root channel, and leave.")
    parser.add_argument("name")
    parser.add_argument("message", nargs="*")
    parser.add_argument("--stay", type=float, default=5, metavar="SECONDS",
                        help="how long to stay after the last message (default: 5)")
    arguments = parser.parse_args()
    bot = Bot(arguments.name)
    for message in arguments.message:
        bot.say(message)
    # The server drops silent users after 30 s, which is fine for a bot.
    time.sleep(arguments.stay)
    bot.close()


if __name__ == "__main__":
    main()
