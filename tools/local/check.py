"""Uses the running local product through the portal's address, as a browser would (`make local-check`).

Standard library only. The session cookie is `Secure`: browsers accept that on localhost, Python's
cookie jar does not, so cookies are kept by hand here.
"""

import http.client
import json
import pathlib
import subprocess
import sys
import time
import urllib.parse
import uuid

PORTAL = "localhost:5173"
STATE = pathlib.Path.home() / ".local/state/psc-local-check"
EVIDENCE = STATE / "evidence"


def call(method, url, body=None, headers=None, cookies=None):
    parts = urllib.parse.urlsplit(url)
    connection = http.client.HTTPConnection("127.0.0.1", parts.port, timeout=30)
    sent = {"Host": parts.netloc, **(headers or {})}
    if cookies:
        sent["Cookie"] = "; ".join(f"{k}={v}" for k, v in cookies.items())
    target = parts.path + (f"?{parts.query}" if parts.query else "")
    connection.request(method, target, body, sent)
    response = connection.getresponse()
    data = response.read()
    if cookies is not None:
        for line in response.headers.get_all("Set-Cookie") or []:
            name, _, value = line.split(";")[0].partition("=")
            if value:
                cookies[name] = value
            else:
                cookies.pop(name, None)
    return response, data


def expect(condition, what):
    print(("ok    " if condition else "FAILED ") + what)
    if not condition:
        sys.exit(1)


class Person:
    """One signed-in sample person."""

    def __init__(self, idp, name):
        self.cookies = {}
        start, _ = call("GET", f"http://{PORTAL}/api/v1/auth/login", cookies=self.cookies)
        claims = {
            "idp": idp,
            "email": f"{name}@{idp}.example.test",
            "email_verified": True,
            "auth_time": int(time.time()),
        }
        form = urllib.parse.urlencode({"username": f"{idp}-{name}", "claims": json.dumps(claims)})
        kind = {"Content-Type": "application/x-www-form-urlencoded"}
        signin, _ = call("POST", start.headers["Location"], form, kind)
        back = signin.headers["Location"]
        expect(back.startswith(f"http://{PORTAL}/api/v1/auth/callback"), f"{idp}/{name}: sign-in returns to the portal")
        done, _ = call("GET", back, cookies=self.cookies)
        expect(
            done.status == 302 and done.headers["Location"] == f"http://{PORTAL}/",
            f"{idp}/{name}: signed in",
        )

    def get(self, path):
        response, data = call("GET", f"http://{PORTAL}/api/v1{path}", cookies=self.cookies)
        return response.status, json.loads(data) if data else None

    def post(self, path, body):
        headers = {
            "Content-Type": "application/json",
            "Idempotency-Key": str(uuid.uuid4()),
            "X-CSRF-Token": self.get("/auth/csrf")[1]["token"],
        }
        response, data = call("POST", f"http://{PORTAL}/api/v1{path}", json.dumps(body), headers, self.cookies)
        return response.status, json.loads(data) if data else None


def samples():
    """Synthetic files. Forbidden content is put together here, so that none is in the repository."""
    digits = "411111" + "000000123"
    total = sum(sum(divmod(int(d) * (2 - i % 2), 10)) for i, d in enumerate(reversed(digits)))
    card = digits + str(-total % 10)
    eicar = "X5O!P%@AP[4\\PZX54(P^)7CC)7}" + "-".join(["$EICAR", "STANDARD", "ANTIVIRUS", "TEST", "FILE!$H+H*"])
    return [
        ("review.csv", "text/csv", "control,owner\nCHG-1,ops\n", "accepted", None, "clean"),
        ("cards.csv", "text/csv", f"store,card\nsample,{card}\n", "accepted", None, "redacted"),
        ("swipe.log", "text/plain", f"log\n;{card}=2812101123456789?\n", "rejected", "dlp_prohibited_content", None),
        ("test.txt", "text/plain", eicar, "rejected", "malware_detected", None),
    ]


def send_file(target, content):
    """What the browser does: the signed fields, then the file; no cookie."""
    parts = [*target["fields"].items(), ("file", content)]
    body = ""
    for name, value in parts:
        extra = '; filename="f"' if name == "file" else ""
        body += f'--sample\r\nContent-Disposition: form-data; name="{name}"{extra}\r\n\r\n{value}\r\n'
    kind = {"Content-Type": "multipart/form-data; boundary=sample", "Origin": f"http://{PORTAL}"}
    return call("POST", target["url"], (body + "--sample--\r\n").encode(), kind)[0].status


def check_evidence(person, other, assessment):
    requirement = person.get(f"/assessments/{assessment}/requirements")[1]["items"][0]["requirementId"]
    expected = {}
    for name, kind, content, stage, reason, dlp in samples():
        new = {
            "assessmentId": assessment,
            "requirementIds": [requirement],
            "fileName": name,
            "contentType": kind,
            "sizeBytes": len(content),
        }
        status, target = person.post("/evidence/uploads", new)
        expect(status == 201, f"{name}: announced")
        forged = {**target, "fields": {**target["fields"], "Content-Type": "text/html"}}
        expect(send_file(forged, content) == 403, f"{name}: refused with a changed form")
        expect(send_file(target, content) == 204, f"{name}: sent")
        expect(send_file(target, content) == 409, f"{name}: not taken twice")
        expected[target["uploadId"]] = (name, stage, reason, dlp)
    path = f"/assessments/{assessment}/evidence-uploads"
    end = time.monotonic() + 60
    while True:
        uploads = {u["uploadId"]: u for u in person.get(path)[1]["items"]}
        if all(u["stage"] in ("accepted", "rejected", "failed") for u in uploads.values()):
            break
        expect(time.monotonic() < end, "all files are checked within a minute")
        time.sleep(1)
    expect(set(uploads) == set(expected), "the list shows every file")
    for upload_id, (name, stage, reason, dlp) in expected.items():
        upload = uploads[upload_id]
        expect((upload["stage"], upload["reason"]) == (stage, reason), f"{name}: {stage} {reason or ''}")
        expect((upload["fileName"] == name) == (stage == "accepted"), f"{name}: its name is kept only if accepted")
        if stage == "accepted":
            record = f"/evidence/records/{upload['evidenceId']}"
            found = person.get(record)[1]["pipeline"]["dlp"]
            expect(found["outcome"] == dlp, f"{name}: {dlp}, {found.get('categories')}")
            expect(other.get(record)[0] == 404, f"{name}: company 2 cannot see its record")
        expect(other.get(f"/evidence/uploads/{upload_id}")[0] == 404, f"{name}: company 2 cannot see its state")
    expect(other.get(path)[0] == 404, "company 2 cannot list the files")
    # A stage deletes its input just after Core shows the outcome.
    end = time.monotonic() + 10
    while True:
        kinds = {f.relative_to(EVIDENCE).parts[0] for f in EVIDENCE.rglob("*") if f.is_file()}
        if kinds == {"evidence", "received"} or time.monotonic() > end:
            break
        time.sleep(0.5)
    expect(kinds == {"evidence", "received"}, "no original and no intermediate copy is left on the disk")
    secret = samples()[1][2].split(",")[-1].strip().encode()
    files = [f for f in STATE.rglob("*") if f.is_file()]
    expect(not any(secret in f.read_bytes() for f in files), "the card number is in no stored file and no log")
    dump = ["docker", "exec", "psc-local-check-db", "pg_dump", "-U", "postgres", "-d", "psc", "--data-only"]
    rows = subprocess.run(dump, check=True, capture_output=True, timeout=60).stdout  # noqa: S603
    expect(b"evidence_upload" in rows and secret not in rows, "nor in the database")


def check_facts(manager, other, assessment):
    """A chat message is encrypted, and card data in it is replaced before that."""
    path = f"/assessments/{assessment}"
    card = samples()[1][2].split(",")[-1].strip()
    words = "The harbour office keeps the backup tapes"
    status, stored = manager.post(f"{path}/chat/messages", {"text": f"{words}. Card {card}"})
    expect((status, stored["dlpOutcome"]) == (201, "redacted"), "a chat message is saved, its card number replaced")
    shown = manager.get(f"{path}/chat/messages")[1]["messages"][0]["text"]
    expect(words in shown and card not in shown, "and shown without it")
    dump = ["docker", "exec", "psc-local-check-db", "pg_dump", "-U", "postgres", "-d", "psc", "--data-only"]
    rows = subprocess.run(dump, check=True, capture_output=True, timeout=60).stdout  # noqa: S603
    expect(b"chat_message" in rows and words.encode() not in rows, "its text is not readable in the database")
    fact = {"fact": "environment.stores_demo_data", "value": True}
    expect(other.post(f"{path}/facts", fact)[0] in (403, 404), "company 2 cannot answer for company 1")
    expect(other.get(f"{path}/facts")[0] in (403, 404), "nor read its answers")
    expect(other.get(f"{path}/chat/messages")[0] in (403, 404), "nor its chat")


def check_ai(other, assessment):
    """The simulated model runs through Core and the AI service; the browser check uses its results."""
    expect(other.get("/ai-status") == (200, {"mode": "simulated"}), "the simulated AI runs, at no cost")
    expect(other.get(f"/assessments/{assessment}/agent-runs")[0] in (403, 404), "company 2 sees no run of company 1")
    ai = (STATE / "ai/ai.toml").read_text()
    expect('adapter = "fake"' in ai and "key_file" not in ai, "no provider and no key is configured")


def main():
    page, html = call("GET", f"http://{PORTAL}/")
    expect(page.status == 200 and b'id="root"' in html, "the portal is served")
    expect("default-src 'self'" in page.headers["Content-Security-Policy"], "with its content rules")
    _, login = call("GET", call("GET", f"http://{PORTAL}/api/v1/auth/login")[0].headers["Location"])
    expect(b"Choose a sample person" in login, "the sign-in page lists the sample people")

    manager = Person("blue-river", "manager")
    status, organizations = manager.get("/organizations")
    names = {o["name"]: o["organizationId"] for o in organizations["items"]}
    expect(status == 200 and set(names) == {"Blue River Europe", "Blue River Gateway"}, "company 1 sees its organisations")
    europe = names["Blue River Europe"]
    product = manager.get(f"/organizations/{europe}/products")[1]["items"][0]["productId"]
    environment = manager.get(f"/products/{product}/environments")[1][0]["environmentId"]
    packs = {p["packId"] for p in manager.get("/packs")[1]}
    expect(packs == {"sds-1", "sds-2"}, "both sample packs can be used")
    for pack in sorted(packs):
        new = {"environmentId": environment, "packIds": [pack], "name": f"Check {pack}"}
        status, created = manager.post("/assessments", new)
        expect(status == 201, f"an assessment is created with {pack}")
        status, coverage = manager.get(f"/assessments/{created['assessmentId']}/coverage")
        expect(status == 200 and coverage["totalRequirements"] > 0, "and lists its requirements")
    expect(len(manager.get(f"/assessments?organizationId={europe}")[1]["items"]) == 2, "the organisation lists both")

    auditor = Person("blue-river", "auditor")
    status, _ = auditor.post("/assessments", new)
    expect(status == 403, "the read-only auditor may not create one")

    other = Person("cedar", "admin")
    expect(other.get("/assessments")[1]["items"] == [], "company 2 sees no assessment of company 1")
    expect(other.get(f"/assessments/{created['assessmentId']}")[0] == 404, "not even by its address")
    expect(other.get(f"/assessments?organizationId={europe}")[0] == 404, "nor by its organisation")
    check_evidence(manager, other, created["assessmentId"])
    check_ai(other, created["assessmentId"])
    check_facts(manager, other, created["assessmentId"])
    print("\nThe local product works.")


main()
