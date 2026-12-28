"""Uses the running local product through the portal's address, as a browser would (`make local-check`).

Standard library only. The session cookie is `Secure`: browsers accept that on localhost, Python's
cookie jar does not, so cookies are kept by hand here.
"""

import http.client
import json
import sys
import time
import urllib.parse
import uuid

PORTAL = "localhost:5173"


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
    print("\nThe local product works.")


main()
