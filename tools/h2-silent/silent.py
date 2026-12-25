"""silent.py [LISTEN_HOST:]PORT UPSTREAM_HOST:PORT [LOG] : what a phone's connections look like after Wi-Fi gave way to a mast.
Every connection open when the signal comes goes silent for good, without being closed; new ones pass as usual.
  kill -USR1 PID   silence what is open now (as often as you like)
The log: connection numbers, when each opened, was silenced, and bytes the phone still sent into silence. No contents."""
import asyncio, signal, sys, time
L, U = sys.argv[1], sys.argv[2]; HOST, PORT = L.rsplit(":", 1) if ":" in L else ("127.0.0.1", L); UH, UP = U.rsplit(":", 1)
LOG = open(sys.argv[3], "a", buffering=1) if len(sys.argv) > 3 else sys.stdout; T = time.monotonic(); live = {}; n = 0
def note(x): print("%s %8.3f %s" % (time.strftime("%H:%M:%S"), time.monotonic() - T, x), file=LOG, flush=True)
class C: silent = False
async def pipe(r, w, c, up):
    try:
        while b := await r.read(65536):
            if c.silent:
                if up: note("#%d sent %d bytes into silence" % (c.n, len(b)))
                continue
            w.write(b); await w.drain()
    except OSError: pass
    if not c.silent:
        try: w.close()
        except OSError: pass
async def handle(r, w):
    global n; n += 1; c = C(); c.n = n; live[n] = c; note("#%d open" % n)
    try:
        ur, uw = await asyncio.open_connection(UH, int(UP)); await asyncio.gather(pipe(r, uw, c, True), pipe(ur, w, c, False)); uw.close()
    except OSError as e: note("#%d %s" % (c.n, type(e).__name__))
    finally: live.pop(c.n, None); w.close(); note("#%d closed" % c.n)
def hush():
    note("SILENT from now: " + (" ".join("#%d" % k for k in live) or "nothing was open"))
    for c in live.values(): c.silent = True
async def main():
    asyncio.get_running_loop().add_signal_handler(signal.SIGUSR1, hush)
    async with await asyncio.start_server(handle, HOST, int(PORT)) as s: note("listening on %s -> %s" % (L, U)); await s.serve_forever()
asyncio.run(main())
