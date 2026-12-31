#!/usr/bin/env python3
"""Timing TCP proxy for llama.cpp RPC: listen on 39101.. and forward to 29101.. (adb forwards).

Records (t, port, dir, bytes) for every chunk while the file TRACE_ON exists, and dumps them as
JSON lines to OUT when TRACE_ON is removed after having existed.
"""
import asyncio, os, sys, time, json

PORTS = [int(p) for p in sys.argv[1].split(",")]  # upstream ports, e.g. 29107,29103,29105,29101
OFFSET = 10000
DIR = os.environ.get("PC_TRACE_DIR", os.path.dirname(os.path.abspath(__file__)))
FLAG = os.path.join(DIR, "TRACE_ON")
OUT = os.path.join(DIR, "trace.jsonl")
events = []
was_on = False


def on():
    return os.path.exists(FLAG)


async def pipe(reader, writer, port, d):
    try:
        while True:
            b = await reader.read(1 << 20)
            if not b:
                break
            if on():
                events.append((time.monotonic(), port, d, len(b)))
            writer.write(b)
            await writer.drain()
    except Exception:
        pass
    finally:
        try:
            writer.close()
        except Exception:
            pass


def handler(port):
    async def h(cr, cw):
        sock = cw.get_extra_info("socket")
        import socket
        sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        ur, uw = await asyncio.open_connection("127.0.0.1", port)
        uw.get_extra_info("socket").setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        await asyncio.gather(pipe(cr, uw, port, ">"), pipe(ur, cw, port, "<"))
    return h


async def watcher():
    global was_on, events
    while True:
        await asyncio.sleep(0.5)
        if on():
            was_on = True
        elif was_on:
            with open(OUT, "w") as f:
                for e in events:
                    f.write(json.dumps(e) + "\n")
            print(f"dumped {len(events)} events", flush=True)
            events = []
            was_on = False


async def main():
    for p in PORTS:
        await asyncio.start_server(handler(p), "127.0.0.1", p + OFFSET)
    print("listening", [p + OFFSET for p in PORTS], flush=True)
    await watcher()


asyncio.run(main())
