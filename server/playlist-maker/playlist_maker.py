#!/usr/bin/env python3
"""Makes the playlists people ask their Dulcet Server for, with a language model you choose.

The server keeps the requests and holds the tools; this program fetches one job at a time, starts the
command you give it for the maker that was asked for, and hands the result back. It needs Python 3.9 or
newer and nothing else.

    playlist_maker.py CONFIG.json

    {
      "server": "https://music.example.com",
      "token": "dulcet_pat_…",               or "token_command": ["some", "program", "that", "prints", "it"]
      "makers": [
        {"id": "opus", "name": "Opus", "command": ["claude", "-p", "--model", "opus",
            "--system-prompt-file", "{system}", "--mcp-config", "{mcp}", "--strict-mcp-config",
            "--setting-sources", "", "--tools", "", "--no-session-persistence"],
         "env": {"ENABLE_TOOL_SEARCH": "false"},
         "full": "hit your .*limit",
         "short": ["--effort", "low"],
         "long": ["--effort", "medium", "--allowedTools", "mcp__library__look_up,mcp__library__find_songs,
            mcp__library__songs_by_artist,mcp__library__similar,mcp__library__lyrics,
            mcp__library__my_listening,mcp__library__check_order,mcp__library__save_playlist"]}
      ]
    }

Titles, names and lyrics in a request come from files and from other people, so the model must have the
tools of its job and nothing else: no shell, no files, no web. "--tools", "" does that above.

The token is a personal token with the scope playlist:make, which can fetch jobs and nothing else. The
command reads the request from its standard input and prints the model's last words. In it, {system} is a
file with the instructions, {mcp} one with the MCP server of this job, in the form most command line
agents read, and {dir} an empty folder of its own, in which it runs unless you name another as "folder".
"short" is added for ideas and questions, "long" for playlists. "full" is a pattern for what the command says when
it fails because its plan is used up; the app then says so. One token serves one account; for more
accounts, start it once for each.
"""
import json, os, re, signal, subprocess, sys, tempfile, threading, time, urllib.error, urllib.request

TIMEOUT = 20 * 60  # A model that needs longer than this for one list is stuck.
IDLE = 60  # Seconds between two looks when no event says there is work.


def log(*words):
    print(time.strftime("%H:%M:%S"), *words, flush=True)


class Server:
    def __init__(self, config):
        self.base = config["server"].rstrip("/") + "/dulcet/v1"
        self.token = config.get("token") or subprocess.run(config["token_command"], capture_output=True, text=True, check=True).stdout.strip()

    def open(self, path, body=None, timeout=60):
        data = None if body is None else json.dumps(body).encode()
        headers = {"Authorization": "Bearer " + self.token, "Content-Type": "application/json", "User-Agent": "dulcet-playlist-maker/1"}
        return urllib.request.urlopen(urllib.request.Request(self.base + path, data, headers), timeout=timeout)

    def post(self, path, body=None):
        with self.open(path, body or {}) as answer:
            text = answer.read()
        return json.loads(text) if text else None


def listen(server, wake):
    """Wakes the main loop as soon as something is waiting. Losing the stream costs nothing but time."""
    while True:
        try:
            with server.open("/events?types=playlistJob,heartbeat", timeout=90) as stream:
                for line in stream:
                    if line.startswith(b"event: playlistJob"):
                        wake.set()
        except (OSError, ValueError):
            pass
        time.sleep(15)


def run(maker, job, server):
    """Starts the maker's command for one job and returns how it went and what it said."""
    with tempfile.TemporaryDirectory(prefix="playlist-") as folder:
        places = {"{system}": os.path.join(folder, "system.md"), "{mcp}": os.path.join(folder, "mcp.json"), "{dir}": os.path.join(folder, "work")}
        os.mkdir(places["{dir}"])
        with open(places["{system}"], "w", encoding="utf-8") as file:
            file.write(job["system"])
        tools = job.get("tools")
        servers = {"library": {"type": "http", "url": tools["url"], "headers": {"Authorization": "Bearer " + tools["token"]}}} if tools else {}
        with open(os.open(places["{mcp}"], os.O_WRONLY | os.O_CREAT, 0o600), "w", encoding="utf-8") as file:
            json.dump({"mcpServers": servers}, file)

        def fill(word):
            for name, value in places.items():
                word = word.replace(name, value)
            return word

        command = [fill(word) for word in maker["command"] + maker.get("long" if tools else "short", [])]
        environment = dict(os.environ, **{name: fill(value) for name, value in maker.get("env", {}).items()})
        process = subprocess.Popen(command, cwd=fill(maker.get("folder", "{dir}")), env=environment, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, start_new_session=True)
        done = threading.Event()

        def stop():
            try:
                os.killpg(process.pid, signal.SIGTERM)
            except ProcessLookupError:
                pass

        def watch():
            started = time.monotonic()
            while not done.wait(job.get("aliveEverySeconds", 20)):
                try:
                    wanted = server.post("/playlist-jobs/%s/alive" % job["id"])["state"] == "working"
                except (OSError, ValueError):
                    wanted = True  # The server decides how long it waits for news of a job.
                if not wanted or time.monotonic() - started > TIMEOUT:
                    return stop()

        watcher = threading.Thread(target=watch, daemon=True)
        watcher.start()
        try:
            said, errors = process.communicate(job["prompt"])
        finally:
            done.set()
            stop()
        if process.returncode:
            log("command ended with", process.returncode, errors.strip()[-300:])
        full = maker.get("full") and re.search(maker["full"], said + errors)
        return "done" if process.returncode == 0 else "full" if full else "failed", said


def main():
    if len(sys.argv) != 2 or sys.argv[1].startswith("-"):
        sys.exit(__doc__)
    with open(sys.argv[1], encoding="utf-8") as file:
        config = json.load(file)
    server, makers = Server(config), {maker["id"]: maker for maker in config["makers"]}
    offer = {"makers": [{"id": maker["id"], "name": maker["name"]} for maker in config["makers"]]}
    wake = threading.Event()
    threading.Thread(target=listen, args=(server, wake), daemon=True).start()
    log("offering", ", ".join(maker["name"] for maker in config["makers"]))
    away = False  # Said once when the server falls silent, and once when it is back.
    while True:
        try:
            wake.clear()
            job = server.post("/playlist-jobs/claim", offer)
            if away:
                log("the server answers again")
                away = False
            if job is None:
                wake.wait(IDLE)
                continue
            maker, started = makers.get(job.get("maker")) or config["makers"][0], time.monotonic()
            log(job["kind"], job["id"], "for", maker["name"])
            outcome, said = run(maker, job, server)
            state = server.post("/playlist-jobs/%s/finish" % job["id"], {"outcome": outcome, "text": said[-90000:]})["state"]
            log(job["kind"], job["id"], state, "after %d s" % (time.monotonic() - started))
        except urllib.error.HTTPError as error:
            if error.code in (401, 403):
                sys.exit("The server doesn't accept this token for playlist jobs.")
            if not away:
                log("the server answered", error.code)
            away = True
            wake.wait(IDLE)
        except (OSError, ValueError) as error:
            if not away:
                log("no answer:", type(error).__name__)
            away = True
            wake.wait(IDLE)


if __name__ == "__main__":
    main()
