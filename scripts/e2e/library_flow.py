r"""Acceptance scenario for docs/19 step 2: private library and reading history, through the gateway.

Run against the full e2e stack (see moderation_flow.py for the commands). Takes a few seconds.
"""
import sys, uuid
from concurrent.futures import ThreadPoolExecutor

sys.path.insert(0, __file__.rsplit("\\", 1)[0].rsplit("/", 1)[0])
from moderation_flow import approve, check, http, new_post, psql, results, user, version, wait  # noqa: E402
from roles_flow import refreshed, set_role  # noqa: E402


def main():
    admin, a, b = user("admin"), user("reader"), user("reader")
    # Through the API, so that user-service learns of it and gives the administrator an author page.
    assert set_role(user("root", "ADMIN"), admin, "ADMIN") == 200
    refreshed(admin)
    # A second device is a second session of the same account.
    s, tokens, _ = http("POST", "/auth/login", {"identifier": a["name"], "password": "E2e-password-1"})
    assert s == 200, (s, tokens)
    a2 = {**a, "token": tokens["accessToken"]}
    category = http("POST", "/api/admin/categories", {"name": "Library " + uuid.uuid4().hex[:4]}, admin["token"])[1]["slug"]

    def library(u, shelf="bookmarks"):
        s, page, _ = http("GET", f"/api/me/{shelf}", token=u["token"])
        assert s == 200, (s, page)
        return [i["post"]["id"] for i in page["items"]]

    def published():
        pid = new_post(admin, category, "Library " + uuid.uuid4().hex[:6])
        assert approve(admin, pid, version(admin, pid)) == 204  # an administrator may approve their own post
        return pid

    one, two = published(), published()

    s = [http("GET", "/api/me/bookmarks")[0], http("PUT", f"/api/me/bookmarks/{one}")[0], http("PUT", f"/api/me/history/{one}")[0]]
    check("a guest has no library", s == [401] * 3, str(s))
    slug = http("GET", f"/api/admin/posts/{one}", token=admin["token"])[1]["slug"]
    s = http("GET", f"/api/posts/{slug}")[0]
    check("... and still reads", s == 200, str(s))

    with ThreadPoolExecutor(8) as pool:
        s = list(pool.map(lambda _: http("PUT", f"/api/me/bookmarks/{one}", token=a["token"])[0], range(8)))
    rows = psql("post_db", f"SELECT count(*) FROM reader_bookmarks WHERE user_id = '{a['id']}'")
    check("saving 8 times at once leaves one row", s == [204] * 8 and rows == "1", f"{s} rows={rows}")
    check("the other device sees it", library(a2) == [one] and
          http("GET", f"/api/me/bookmarks/{one}", token=a2["token"])[1] == {"saved": True})
    check("another reader does not", library(b) == [] and
          http("GET", f"/api/me/bookmarks/{one}", token=b["token"])[1] == {"saved": False})
    s = http("DELETE", f"/api/me/bookmarks/{one}", token=a2["token"])[0]
    check("removing on the other device", s == 204 and library(a) == [], str(s))

    before = http("GET", f"/api/posts/{slug}")[1]["viewCount"]
    s = [http("PUT", f"/api/me/history/{p}", token=a["token"])[0] for p in (one, two, one)]
    check("history: one entry per post, last read first", s == [204] * 3 and library(a2, "history") == [one, two], str(s))
    check("history is private", library(b, "history") == [])
    after = http("GET", f"/api/posts/{slug}")[1]["viewCount"]
    check("recording history counts no view", after - before <= 1, f"{before} -> {after}")

    first = http("GET", "/api/me/history?limit=1", token=a["token"])[1]
    second = http("GET", f"/api/me/history?limit=1&cursor={first['nextCursor']}", token=a["token"])[1]
    check("pages", [first["items"][0]["post"]["id"], second["items"][0]["post"]["id"], second["nextCursor"]] == [one, two, None])
    check("entries carry the author", wait(lambda: http("GET", "/api/me/history?limit=1", token=a["token"])[1]
          ["items"][0]["post"]["author"]["username"] == admin["name"]))
    s = [http("GET", "/api/me/history?cursor=x", token=a["token"])[0], http("PUT", "/api/me/bookmarks/x", token=a["token"])[0]]
    check("bad input -> 400", s == [400, 400], str(s))

    http("PUT", f"/api/me/bookmarks/{one}", token=a["token"])
    http("PUT", f"/api/me/bookmarks/{two}", token=a["token"])
    s = http("DELETE", f"/api/posts/{one}", token=admin["token"])[0]
    check("an archived post leaves the library", s == 204 and library(a) == [two] and library(a, "history") == [two], str(s))
    s = http("PUT", f"/api/me/bookmarks/{one}", token=a["token"])[0]
    check("... and cannot be saved", s == 404, str(s))
    s = http("DELETE", "/api/me/history", token=a["token"])[0]
    check("clearing history keeps saved posts", s == 204 and library(a, "history") == [] and library(a) == [two], str(s))

    failed = [r for r in results if not r[1]]
    print(f"\n{len(results) - len(failed)}/{len(results)} checks passed")
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
