#!/usr/bin/env python3
"""Loopback Live WebSocket. Echo one downlink frame for each voiced uplink frame."""
import asyncio
import base64
import hashlib
import json
from pathlib import Path
import struct
import sys
import time

MAGIC = b"258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
SILENCE = base64.b64encode(bytes(960)).decode()
connections = 0


def encode(opcode, content):
    length = len(content)
    size = bytes([length]) if length < 126 else b"\x7e" + struct.pack("!H", length)
    return bytes([0x80 | opcode]) + size + content


async def read_frame(reader):
    start, size = await reader.readexactly(2)
    assert start & 0x80 and size & 0x80, (start, size)
    size &= 0x7F
    if size == 126:
        size = struct.unpack("!H", await reader.readexactly(2))[0]
    assert size < 10_000
    mask = await reader.readexactly(4)
    content = await reader.readexactly(size)
    pad = (mask * ((size + 3) // 4))[:size]
    plain = (int.from_bytes(content, "big") ^ int.from_bytes(pad, "big")).to_bytes(size, "big")
    return start & 0x0F, plain


async def serve(reader, writer):
    global connections
    call_number = 0
    voiced = 0
    received = 0
    closed = False
    previous = 0
    gaps = []
    try:
        request = await reader.readuntil(b"\r\n\r\n")
        lines = request.strip().split(b"\r\n")
        assert lines[0] == b"GET /v1/live/sessions HTTP/1.1", lines[0]
        headers = {name.lower(): value.strip() for name, value in (line.split(b":", 1) for line in lines[1:])}
        assert b"authorization" not in headers
        accept = base64.b64encode(hashlib.sha1(headers[b"sec-websocket-key"] + MAGIC).digest())
        writer.write(b"HTTP/1.1 101 Switching Protocols\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n"
                     b"Sec-WebSocket-Accept: " + accept + b"\r\n\r\n")
        opcode, content = await read_frame(reader)
        event = json.loads(content)
        assert opcode == 1 and event["type"] == "session.start"
        assert event["session"]["audio"]["format"]["rate"] == 24000
        connections += 1
        call_number = connections
        writer.write(encode(1, json.dumps({"type": "session.started", "session": {"id": str(call_number),
                                                                                "model": "gpt-live-1"}}).encode()))
        await writer.drain()
        while True:
            opcode, content = await read_frame(reader)
            if opcode == 8:
                writer.write(encode(8, content))
                break
            if opcode == 9:
                writer.write(encode(10, content))
                continue
            assert opcode == 1
            event = json.loads(content)
            if event["type"] == "session.close":
                closed = True
                writer.write(encode(1, b'{"type":"session.closed","reason":"close_requested"}'))
                await writer.drain()
                continue
            assert event["type"] == "session.input_audio.append", event["type"]
            received += 1
            audio = event["audio"]
            assert len(audio) == 1280
            if audio != SILENCE:
                voiced += 1
                now = time.monotonic_ns()
                if previous:
                    gaps.append((now - previous) // 100_000)
                previous = now
                writer.write(encode(1, f'{{"type":"session.output_audio.delta","delta":"{audio}"}}'.encode()))
                await writer.drain()
    except (asyncio.IncompleteReadError, ConnectionError):
        pass
    finally:
        writer.close()
        if call_number:
            print(json.dumps({"call": call_number, "voiced": voiced, "received": received,
                              "closed": closed, "gap_tenths_ms": gaps}), flush=True)


async def main():
    async with await asyncio.start_server(serve, "127.0.0.1", 0, backlog=128) as server:
        Path(sys.argv[1]).write_text(str(server.sockets[0].getsockname()[1]))
        await server.serve_forever()


asyncio.run(main())
