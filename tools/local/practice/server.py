"""Practice GitHub and Jenkins for `make local`: our own imitation with invented data.

They answer like the parts of the real programs that the collectors read, on this machine only. What
they know is in `github.json` and `jenkins.json`. `PUT /practice/settings` changes the branch protection
of the practice repository, so that a change of a setting can be tried out.

The tokens are printed in the README and open nothing but these servers.
"""

from __future__ import annotations

import argparse
import base64
import copy
import json
import re
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, unquote, urlsplit

HERE = Path(__file__).parent
HOST = "127.0.0.1"
GITHUB_TOKEN = "practice-github-token"  # noqa: S105 - opens only this server
JENKINS_LOGIN = "practice:practice-jenkins-token"


class Data:
    def __init__(self) -> None:
        self.github = json.loads((HERE / "github.json").read_text(encoding="utf-8"))
        self.jenkins = json.loads((HERE / "jenkins.json").read_text(encoding="utf-8"))
        self.lock = threading.Lock()


class Handler(BaseHTTPRequestHandler):
    data: Data
    server_version = "practice"
    sys_version = ""

    def log_message(self, format: str, *args: object) -> None:  # noqa: A002
        """Nothing: a request line is not needed and headers never belong in a log."""

    def answer(self, status: int, body: object, headers: dict[str, str] | None = None) -> None:
        content = json.dumps(body).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(content)))
        for name, value in (headers or {}).items():
            self.send_header(name, value)
        self.end_headers()
        self.wfile.write(content)


class GitHub(Handler):
    def do_GET(self) -> None:  # noqa: N802
        parts = urlsplit(self.path)
        if parts.path == "/health":
            return self.answer(200, {})
        if self.headers.get("Authorization") != f"Bearer {GITHUB_TOKEN}":
            return self.answer(401, {"message": "Bad credentials"})
        found = re.fullmatch(r"/repos/([^/]+/[^/]+)(?:/(.*))?", parts.path)
        with self.data.lock:
            repository = copy.deepcopy(self.data.github.get(unquote(found[1])) if found else None)
        if repository is None:
            return self.answer(404, {"message": "Not Found"})
        rest = unquote(found[2] or "") if found else ""
        entry = repository.get(rest)
        if entry is None:
            return self.answer(404, {"message": "Not Found"})
        if isinstance(entry, dict) and "status" in entry and "message" in entry:
            return self.answer(entry["status"], {"message": entry["message"]})
        if isinstance(entry, list):
            query = parse_qs(parts.query)
            size, page = int(query.get("per_page", ["30"])[0]), int(query.get("page", ["1"])[0])
            more = len(entry) > page * size
            link = {"Link": f'<http://{HOST}/next>; rel="next"'} if more else {}
            return self.answer(200, entry[(page - 1) * size : page * size], link)
        return self.answer(200, entry)

    def do_PUT(self) -> None:  # noqa: N802
        if self.path != "/practice/settings" or self.headers.get("Origin"):
            return self.answer(404, {"message": "Not Found"})
        body = json.loads(self.rfile.read(min(int(self.headers.get("Content-Length", "0")), 65536)))
        approvals = int(body["approvalsRequired"])
        with self.data.lock:
            rules = self.data.github["demo-shop/payments"]["branches/main/protection"]
            rules["required_pull_request_reviews"]["required_approving_review_count"] = approvals
        return self.answer(200, {"approvalsRequired": approvals})


class Jenkins(Handler):
    def do_GET(self) -> None:  # noqa: N802
        path = unquote(urlsplit(self.path).path)
        if path == "/health":
            return self.answer(200, {})
        login = "Basic " + base64.b64encode(JENKINS_LOGIN.encode()).decode()
        if self.headers.get("Authorization") != login:
            return self.answer(401, {})
        entry = self.data.jenkins.get(path)
        return self.answer(404, {}) if entry is None else self.answer(200, entry)


def server(kind: type[Handler], port: int) -> ThreadingHTTPServer:
    handler = type(kind.__name__, (kind,), {"data": Data()})
    return ThreadingHTTPServer((HOST, port), handler)


def main() -> None:
    parser = argparse.ArgumentParser(description="Practice GitHub and Jenkins with invented data.")
    parser.add_argument("--github-port", type=int, default=8091)
    parser.add_argument("--jenkins-port", type=int, default=8092)
    args = parser.parse_args()
    jenkins = server(Jenkins, args.jenkins_port)
    threading.Thread(target=jenkins.serve_forever, daemon=True).start()
    server(GitHub, args.github_port).serve_forever()


if __name__ == "__main__":
    main()
