"""Private loopback workspace running inside the Meow Android app."""

import hmac
import json
import re
import secrets
import tempfile
import threading
from http.client import HTTPConnection, HTTPException
from http.server import ThreadingHTTPServer
from io import BytesIO
from pathlib import Path
from urllib.parse import urlsplit

from builder import BuilderHandler, parse_coding_reply, save
from coding_workspace import FILE_LIMIT, MEDIA_EXTENSIONS, PROJECT_LIMIT, CodingWorkspace, revision_source


HOST = "127.0.0.1"
ASSETS = {
    "/workspace": ("workspace.html", "text/html; charset=utf-8"),
    "/workspace/chat.css": ("workspace.css", "text/css; charset=utf-8"),
    "/workspace/chat.js": ("workspace.js", "text/javascript; charset=utf-8"),
}
VIEW_KEY = re.compile(r"project|(?:draft|thread)\.[0-9a-f]{12}")


def legacy_file(path, output, limit):
    connection = HTTPConnection(HOST, 17888, timeout=2)
    try:
        connection.request("GET", "/api/workspaces" + path)
        with connection.getresponse() as response:
            if response.status != 200 or not 0 <= int(response.getheader("Content-Length", "-1")) <= limit:
                raise ValueError("An earlier project file is unavailable.")
            remaining = int(response.getheader("Content-Length"))
            while remaining:
                chunk = response.read(min(remaining, 128 * 1024))
                if not chunk:
                    raise ValueError("An earlier project file was incomplete.")
                output.write(chunk)
                remaining -= len(chunk)
    finally:
        connection.close()


def legacy_state(path):
    output = BytesIO()
    legacy_file(path, output, 4 * 1024 * 1024)
    return json.loads(output.getvalue())


def copy_legacy_projects(workspace):
    try:
        summaries = legacy_state("")
    except (OSError, ValueError, HTTPException):
        return
    if not isinstance(summaries, list):
        return
    for summary in summaries:
        ident = summary.get("id", "") if isinstance(summary, dict) else ""
        if not isinstance(ident, str) or not re.fullmatch(r"[0-9a-f]{12}", ident) \
                or (workspace.root / ident).exists() or workspace.was_deleted(ident):
            continue
        try:
            copy_legacy_project(workspace, ident)
        except (OSError, ValueError, TypeError, KeyError, HTTPException):
            # Preserve the earlier project intact and retry on the next launch.
            continue


def copy_legacy_project(workspace, ident):
    state = legacy_state(f"/{ident}")
    if state["id"] != ident or state["kind"] not in {"web", "native"} or state["job"]:
        return
    if not re.fullmatch(r"[a-z0-9]{1,24}", state["slug"]) or not 0 <= state["revision"] <= 1000:
        return
    total = 0
    with tempfile.TemporaryDirectory(prefix=".import-", dir=workspace.root) as stage:
        directory = Path(stage) / ident
        (directory / "revisions").mkdir(parents=True)
        (directory / "media").mkdir()
        for revision in range(1, state["revision"] + 1):
            with revision_source(directory, state, revision).open("wb") as output:
                legacy_file(f"/{ident}/source?revision={revision}", output, 1024 * 1024)
        for item in state["media"]:
            name = item["file"]
            if not re.fullmatch(r"[0-9a-f]{16}\.[a-z0-9]+", name) or name.rsplit(".", 1)[1] not in MEDIA_EXTENSIONS:
                raise ValueError("An earlier attachment could not be read.")
            with (directory / "media" / name).open("wb") as output:
                legacy_file(f"/{ident}/media/{name}", output, min(FILE_LIMIT, PROJECT_LIMIT - total))
                total += output.tell()
        if state["apk_revision"] and state["apk_revision"] == state["revision"]:
            with (directory / "App.apk").open("wb") as output:
                legacy_file(f"/{ident}/apk", output, PROJECT_LIMIT + 4 * 1024 * 1024)
        else:
            state["apk_revision"] = 0
        final = legacy_state(f"/{ident}")
        if final["job"] or final["updated"] != state["updated"] or final["revision"] != state["revision"]:
            return
        workspace.save(directory, state)
        with workspace.lock:
            destination = workspace.root / ident
            if not destination.exists() and not workspace.was_deleted(ident):
                directory.replace(destination)


def native_export(*args, **kwargs):
    raise ValueError("Open the earlier App Builder to rebuild this native Java project. Its source is available here.")


class EmbeddedHandler(BuilderHandler):
    def setup(self):
        self.request.settimeout(10)
        super().setup()

    def log_message(self, *_):
        pass

    def local_route(self):
        request = urlsplit(self.path)
        prefix = self.server.prefix
        if request.netloc or request.scheme or self.headers.get_all("Host") != [self.server.authority] \
                or not request.path.startswith(prefix + "/"):
            self.reply({"error": "Page unavailable."}, status=404)
            return None
        path = request.path[len(prefix):]
        self.path = path + ("?" + request.query if request.query else "")
        return path

    def do_GET(self):
        path = self.local_route()
        if path is None:
            return
        if path in ASSETS:
            name, kind = ASSETS[path]
            content = (self.server.root / "web" / name).read_bytes()
            if path == "/workspace":
                content = content.replace(b'"/workspace/', f'"{self.server.prefix}/workspace/'.encode())
            return self.reply(content, kind)
        if path == "/api/session":
            with self.server.workspace.lock:
                return self.reply({"session": self.server.session, "view": self.server.view, "native_builds": True})
        if path == "/api/workspaces" or path.startswith("/api/workspaces/"):
            return self.server.workspace.get(self, path)
        return self.reply({"error": "Page unavailable."}, status=404)

    def do_POST(self):
        path = self.local_route()
        if path is None:
            return
        header = self.headers.get("X-Builder-Session", "")
        origin = "http://" + self.server.authority
        if self.headers.get("Origin", origin) != origin or not header.isascii() \
                or not hmac.compare_digest(header, self.server.session):
            return self.reply({"error": "Reload the project workspace and try again."}, status=403)
        try:
            if path == "/api/view":
                value = self.read_json()
                if any(not VIEW_KEY.fullmatch(key) or not isinstance(item, str) or len(item) > 1200
                       for key, item in value.items()):
                    raise ValueError("Unable to remember this project selection.")
                with self.server.workspace.lock:
                    updated = self.server.view | value
                    if len(json.dumps(updated).encode()) > 512 * 1024:
                        updated = {key: item for key, item in updated.items() if not key.startswith("draft.")} | value
                    save(self.server.root / "view.json", updated)
                    self.server.view = updated
                return self.reply({})
            if path == "/api/workspaces" or path.startswith("/api/workspaces/"):
                return self.server.workspace.post(self)
        except ValueError as error:
            return self.reply({"error": str(error) or "Invalid request."}, status=400)
        return self.reply({"error": "Page unavailable."}, status=404)


def start(root, model, exporter, context):
    from java import jclass
    new_draft = jclass("com.meow.projects.runtime.WorkspaceRuntime$DraftTask")
    work_service = jclass("com.meow.projects.runtime.ProjectWorkService")
    preview_checker = jclass("com.meow.projects.runtime.ProjectPreviewCheck")

    def generate(prompt, profile, draft):
        return parse_coding_reply(str(model.generate(prompt, profile, draft)))

    root = Path(root)
    server = ThreadingHTTPServer((HOST, 0), EmbeddedHandler)
    try:
        server.root = root
        server.prefix = "/" + secrets.token_urlsafe(24)
        server.authority = f"{HOST}:{server.server_port}"
        server.session = secrets.token_urlsafe(24)
        origin = f"http://{server.authority}{server.prefix}"
        server.workspace = CodingWorkspace(root, threading.Lock(), save, generate, native_export, origin,
                                           exporter.build, exporter.buildNative, new_draft=new_draft,
                                           check_java=exporter.checkNative,
                                           check_web=lambda *args: preview_checker.check(context, *args),
                                           set_work_active=lambda active: work_service.setWorkActive(context, active),
                                           supports_prefill=True)
        server.workspace.recover()
        copy_legacy_projects(server.workspace)
        preferences = root / "view.json"
        server.view = json.loads(preferences.read_text()) if preferences.is_file() else {}
        threading.Thread(target=server.serve_forever, name="Meow project workspace", daemon=True).start()
        return origin + "/workspace"
    except BaseException:
        server.server_close()
        raise
