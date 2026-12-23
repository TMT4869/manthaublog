r"""Acceptance scenario for docs/19 step 1: roles through the gateway, with real tokens.

Run against the full e2e stack (see moderation_flow.py for the commands). Takes a few seconds.
"""
import sys, urllib.error, uuid

sys.path.insert(0, __file__.rsplit("\\", 1)[0].rsplit("/", 1)[0])
from moderation_flow import check, http, new_post, notif_count, psql, results, user, version, wait  # noqa: E402
from media_flow import upload  # noqa: E402


def refreshed(u):
    s, b, _ = http("POST", "/auth/refresh", {"refreshToken": u["refresh"]})
    assert s == 200, (s, b)
    u.update(token=b["accessToken"], refresh=b["refreshToken"])


def set_role(admin, u, role):
    return http("PATCH", f"/api/admin/users/{u['id']}/role", {"role": role}, admin["token"])[0]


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
    s = http("POST", f"/api/admin/posts/{pending}/approve", {"version": version(editor, pending)}, editor["token"])[0]
    check("editor approves", s == 204, str(s))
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
