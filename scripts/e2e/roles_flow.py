r"""Acceptance scenario for docs/19 step 1: roles through the gateway, with real tokens.

Run against the full e2e stack (see moderation_flow.py for the commands). Takes a few seconds.
"""
import base64, json, os, socket, sys, time, urllib.error, urllib.request, uuid

sys.path.insert(0, __file__.rsplit("\\", 1)[0].rsplit("/", 1)[0])
from moderation_flow import check, http, new_post, notif_count, psql, results, user, version, wait  # noqa: E402
from media_flow import exists, upload  # noqa: E402


def refreshed(u):
    s, b, _ = http("POST", "/auth/refresh", {"refreshToken": u["refresh"]})
    assert s == 200, (s, b)
    u.update(token=b["accessToken"], refresh=b["refreshToken"])


def set_role(admin, u, role):
    return http("PATCH", f"/api/admin/users/{u['id']}/role", {"role": role}, admin["token"])[0]


def with_headers(method, path, body, headers):
    req = urllib.request.Request("http://localhost:8080" + path, json.dumps(body).encode(), method=method,
                                 headers={"Content-Type": "application/json", **headers})
    try:
        with urllib.request.urlopen(req, timeout=15) as r:
            return r.status
    except urllib.error.HTTPError as e:
        return e.code


def websocket(token):
    """Opens /ws the way a browser does; returns the socket, or the status it was refused with."""
    s = socket.create_connection(("localhost", 8080), timeout=20)
    key = base64.b64encode(os.urandom(16)).decode()
    s.sendall((f"GET /ws?token={token} HTTP/1.1\r\nHost: localhost:8080\r\nUpgrade: websocket\r\n"
               f"Connection: Upgrade\r\nSec-WebSocket-Key: {key}\r\nSec-WebSocket-Version: 13\r\n\r\n").encode())
    head = b""
    while not head.endswith(b"\r\n\r\n"):
        head += s.recv(1)
    status = int(head.split()[1])
    return s if status == 101 else status


def message(s):
    f = s.makefile("rb")
    size = f.read(2)[1] & 127
    return json.loads(f.read(int.from_bytes(f.read(2), "big") if size == 126 else size))


def notifications(u):
    return http("GET", "/api/notifications", token=u["token"])[1]


def upload_status(u):
    try:
        upload(u["token"])
        return 200
    except urllib.error.HTTPError as e:
        return e.code


def main():
    admin, other = user("admin", "ADMIN"), user("author", "AUTHOR")
    person, editor = user("person"), user("editor")
    category = http("POST", "/api/admin/categories", {"name": "Roles " + uuid.uuid4().hex[:4]}, admin["token"])[1]["slug"]
    body = {"title": "Roles " + uuid.uuid4().hex[:6], "content": "Hello world " * 20, "categorySlug": category, "language": "en"}

    # ---- a new account is a reader ----
    me = http("GET", "/api/me", token=person["token"])[1]
    check("registration gives READER", me["role"] == "READER" and me["username"] == person["name"], str(me))
    name = "self_" + uuid.uuid4().hex[:6]
    s, b, _ = http("POST", "/auth/register", {"username": name, "email": f"{name}@e2e.test", "password": "E2e-password-1",
                                              "displayName": name, "role": "ADMIN"})
    stored = psql("auth_db", f"SELECT role FROM users_auth WHERE username = '{name}'")
    check("a role sent with the registration is ignored", s == 201 and stored == "READER", f"{s} {stored}")
    forged = {"X-User-ID": admin["id"], "X-User-Role": "ADMIN"}
    s = [with_headers("POST", "/api/posts", body, forged),
         with_headers("POST", "/api/posts", body, {**forged, "Authorization": "Bearer " + person["token"]}),
         with_headers("PATCH", f"/api/admin/users/{person['id']}/role", {"role": "ADMIN"},
                      {**forged, "Authorization": "Bearer " + person["token"]})]
    check("identity headers sent by the client count for nothing", s == [401, 403, 403], str(s))
    for method, path in (("POST", "/api/posts"), ("GET", "/api/posts/mine"), ("GET", "/api/admin/posts/pending"),
                         ("GET", "/api/admin/users"), ("PATCH", f"/api/admin/users/{person['id']}/role")):
        data = {"role": "ADMIN"} if method == "PATCH" else body if method == "POST" else None
        s = http(method, path, data, person["token"])[0]
        check(f"reader: {method} {path.split('?')[0].replace(person['id'], '{id}')} -> 403", s == 403, str(s))
    s = upload_status(person)
    check("reader: upload -> 403", s == 403, str(s))

    # ---- granting AUTHOR ----
    found = http("GET", f"/api/admin/users?query={person['name'].upper()}", token=admin["token"])[1]
    check("admin finds the account", [a["id"] for a in found["content"]] == [person["id"]], str(found)[:80])
    s = set_role(admin, person, "AUTHOR")
    check("admin grants AUTHOR", s == 200, str(s))
    s = http("POST", "/api/posts", body, person["token"])[0]
    check("the token from before is refused at once", s == 401, str(s))
    refreshed(person)
    s, draft, _ = http("POST", "/api/posts", body, person["token"])
    check("after a refresh the author writes", s == 201, str(s))
    s = upload_status(person)
    check("... and uploads", s == 200, str(s))
    check("user-service knows the author", wait(lambda: psql("user_db",
          f"SELECT role FROM account_roles WHERE user_id = '{person['id']}'") == "AUTHOR"))
    picture = upload(person["token"])
    http("DELETE", f"/api/media/{picture}", token=other["token"])
    check("another author cannot delete the picture", exists(person["id"], picture))
    s = [http("PUT", f"/api/posts/{draft['id']}", body, other["token"])[0],
         http("DELETE", f"/api/posts/{draft['id']}", None, other["token"])[0],
         http("POST", f"/api/posts/{draft['id']}/submit", None, other["token"])[0]]
    check("another author cannot touch the post", s == [403] * 3, str(s))

    # ---- editor: reviews, does not administrate ----
    set_role(admin, editor, "EDITOR")
    refreshed(editor)
    pending = new_post(person, category, "Roles review " + uuid.uuid4().hex[:6])
    check("editor is notified of the submission", wait(lambda: notif_count(editor["id"], "post_submitted") == 1))
    s = http("POST", f"/api/admin/posts/{pending}/approve", {"version": 0}, person["token"])[0]
    check("author cannot approve", s == 403, str(s))
    check("a browser without a session gets no live notifications", websocket("x") == 401)
    live = websocket(person["token"])
    time.sleep(1)  # the service subscribes just after the handshake
    s = http("POST", f"/api/admin/posts/{pending}/approve", {"version": version(editor, pending)}, editor["token"])[0]
    check("editor approves", s == 204, str(s))
    sent = message(live)
    live.close()
    check("the author hears of it at once", (sent["type"], sent["userId"]) == ("post_approved", person["id"]), str(sent)[:80])

    # ---- notifications: the reviewers and the author, each their own ----
    returned = new_post(person, category, "Roles returned " + uuid.uuid4().hex[:6])
    s = http("POST", f"/api/admin/posts/{returned}/reject", {"version": version(editor, returned), "reason": "Add sources"},
             editor["token"])[0]
    mine = wait(lambda: [n for n in notifications(person) if n["type"] == "post_rejected"])
    check("the author is told why it was returned", s == 204 and len(mine) == 1 and "Add sources" in mine[0]["body"], str(mine)[:120])
    check("other authors hear nothing", notifications(other) == [])
    http("PUT", f"/api/notifications/{mine[0]['id']}/read", token=editor["token"])
    unread = [n["isRead"] for n in notifications(person) if n["id"] == mine[0]["id"]]
    http("PUT", f"/api/notifications/{mine[0]['id']}/read", token=person["token"])
    read = [n["isRead"] for n in notifications(person) if n["id"] == mine[0]["id"]]
    check("only the recipient marks it as read", (unread, read) == ([False], [True]), f"{unread} {read}")
    s = [set_role(editor, person, "ADMIN"), http("GET", "/api/admin/users", token=editor["token"])[0],
         http("POST", "/api/admin/categories", {"name": "x"}, editor["token"])[0],
         http("POST", "/api/posts", body, editor["token"])[0]]
    check("editor cannot manage roles or categories, or write", s == [403] * 4, str(s))
    own = new_post(admin, category, "Roles own " + uuid.uuid4().hex[:6])
    s = http("POST", f"/api/admin/posts/{own}/approve", {"version": version(admin, own)}, admin["token"])[0]
    check("an administrator approves their own post", s == 204, str(s))

    # ---- taking AUTHOR away ----
    s = set_role(admin, person, "READER")
    check("admin revokes AUTHOR", s == 200, str(s))
    s = [http("PUT", f"/api/posts/{draft['id']}", body, person["token"])[0], upload_status(person)]
    check("the old author token is refused at once", s == [401, 401], str(s))
    s = http("GET", f"/api/posts/{draft['slug']}", token=person["token"])[0]
    check("... and shows no draft on the public route", s == 403, str(s))
    refreshed(person)
    s = [http("PUT", f"/api/posts/{draft['id']}", body, person["token"])[0], upload_status(person)]
    check("after a refresh: 403", s == [403, 403], str(s))
    log = psql("auth_db", f"SELECT string_agg(old_role || '>' || new_role, ' ' ORDER BY id) FROM role_changes "
                          f"WHERE user_id = '{person['id']}' AND changed_by = '{admin['id']}'")
    check("both changes are on record", log == "READER>AUTHOR AUTHOR>READER", log)
    check("user-service follows", wait(lambda: psql("user_db",
          f"SELECT role FROM account_roles WHERE user_id = '{person['id']}'") == "READER"))

    failed = [r for r in results if not r[1]]
    print(f"\n{len(results) - len(failed)}/{len(results)} checks passed")
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
