r"""Acceptance scenario for docs/19 step 4: editing, review and public author pages, through the gateway.

Run against the full e2e stack (see moderation_flow.py for the commands). Takes under a minute.
"""
import sys, urllib.request, uuid
from concurrent.futures import ThreadPoolExecutor

sys.path.insert(0, __file__.rsplit("\\", 1)[0].rsplit("/", 1)[0])
from moderation_flow import approve, check, http, new_post, posts_count, results, user, version, wait  # noqa: E402
from media_flow import PUBLIC, upload  # noqa: E402
from roles_flow import refreshed, set_role  # noqa: E402


def main():
    admin, editor, reader, author, other = (user("admin", "ADMIN"), user("editor", "EDITOR"), user("reader"),
                                            user("author"), user("other"))
    for a in (author, other):
        assert set_role(admin, a, "AUTHOR") == 200
        refreshed(a)
    category = http("POST", "/api/admin/categories", {"name": "Authors " + uuid.uuid4().hex[:4]}, admin["token"])[1]["slug"]

    def page(name, token=None):
        s, b, _ = http("GET", f"/api/authors/{name}", token=token)
        return b if s == 200 else s

    def listed():
        return [a["username"] for a in http("GET", "/api/authors?size=100")[1]["content"]]

    def found(query, title):
        return next((r for r in http("GET", "/api/search?q=" + urllib.request.quote(query))[1] if r["title"] == title), None)

    # ---- who has a public page ----
    s = [page(reader["name"]), page(editor["name"]), http("GET", f"/api/users/{author['name']}")[0]]
    check("readers and editors have no public page", s == [404] * 3, str(s))
    check("a new author has one", wait(lambda: page(author["name"]) != 404))
    check("... and is listed only once published", author["name"] not in listed())
    s = [http("PUT", "/api/users/me", {"bio": "hello"}, u["token"])[0] for u in (reader, editor)]
    check("they cannot publish a profile", s == [403, 403], str(s))
    s = http("PUT", "/api/users/me", {"displayName": "Reader " + uuid.uuid4().hex[:6]}, reader["token"])[0]
    check("... but can change their name", s == 200, str(s))

    # ---- write, get it back, fix it, publish ----
    cover = f"{PUBLIC}/{author['id']}/{upload(author['token'])}"
    title = "Author " + uuid.uuid4().hex[:8]
    tag = "Tag " + uuid.uuid4().hex[:6]
    body = {"title": title, "content": f"# Intro\n\n![picture]({cover})\n\n" + "Hello world " * 20, "coverImageUrl": cover,
            "categorySlug": category, "language": "en", "tags": [tag, "C++"]}
    s, post, _ = http("POST", "/api/posts", body, author["token"])
    assert s == 201, (s, post)
    pid = post["id"]
    slug = tag.lower().replace(" ", "-")
    tagged = lambda: [p["id"] for p in http("GET", f"/api/tags/{slug}/posts")[1]["content"]]
    counts = lambda: {t["slug"]: t["postsCount"] for t in http("GET", "/api/tags")[1]}
    check("a typed tag is created", [t["slug"] for t in post["tags"]] == ["cpp", slug], str(post["tags"]))
    check("... and stays private with the draft", tagged() == [] and slug not in counts())
    path, review = f"/api/posts/{pid}", f"/api/admin/posts/{pid}"
    assert http("POST", path + "/submit", None, author["token"])[0] < 300
    first = version(editor, pid)
    s = [http("PUT", path, body, author["token"])[0], http("DELETE", path, None, author["token"])[0]]
    check("a post under review is locked", s == [400, 400], str(s))
    s = http("POST", review + "/reject", {"version": first, "reason": "Please add sources"}, editor["token"])[0]
    assert s == 204, s
    mine = next(p for p in http("GET", "/api/posts/mine", token=author["token"])[1]["content"] if p["id"] == pid)
    check("the author reads why it came back", (mine["status"], mine["rejectionReason"]) == ("rejected", "Please add sources"), str(mine["rejectionReason"]))
    s = [http("PUT", path, body, author["token"])[0], http("POST", path + "/submit", None, author["token"])[0]]
    check("edit and submit again", max(s) < 300, str(s))
    s = approve(editor, pid, first)
    check("a decision on the old version -> 409", s == 409, str(s))
    now = version(editor, pid)
    with ThreadPoolExecutor(2) as pool:
        s = sorted(pool.map(lambda u: approve(u, pid, now), (editor, admin)))
    check("editor and admin approve at once: one wins", s == [204, 409], str(s))
    s, public, _ = http("GET", f"/api/posts/{post['slug']}")
    check("a guest reads it, with a link to the author", s == 200 and public["author"]["username"] == author["name"], str(s))
    with urllib.request.urlopen(public["coverImageUrl"], timeout=10) as r:
        check("the picture loads from its public URL", r.status == 200 and r.headers["Content-Type"].startswith("image/"),
              r.headers["Content-Type"])
    in_category = [p["id"] for p in http("GET", f"/api/categories/{category}/posts")[1]["content"]]
    check("a guest finds it by category and by tag", in_category == tagged() == [pid] and counts().get(slug) == 1)
    check("the author is listed", wait(lambda: posts_count(author["id"]) == 1) and author["name"] in listed())

    # ---- a profile edit is public at once ----
    hit = wait(lambda: found(title, title))
    check("search links to the author page", hit and hit["authorUsername"] == author["name"], str(hit)[:80])
    other_before = page(other["name"])
    name = "Penname" + uuid.uuid4().hex[:8]
    s = http("PUT", "/api/users/me", {"displayName": name, "bio": "New bio"}, author["token"])[0]
    p = page(author["name"])
    check("a guest sees the new name and bio on the next load", s == 200 and (p["displayName"], p["bio"]) == (name, "New bio"), str(s))
    check("... and the name on the article", http("GET", f"/api/posts/{post['slug']}")[1]["author"]["displayName"] == name)
    hit = wait(lambda: found(name, title))
    check("the article is found by the new name", hit and hit["authorName"] == name, str(hit)[:80])
    check("another author's page is untouched", page(other["name"]) == other_before)

    # ---- deleting ----
    def draft(owner):
        return http("POST", "/api/posts", {**body, "title": "Draft " + uuid.uuid4().hex[:6]}, owner["token"])[1]

    d = draft(author)
    s = [http("DELETE", f"/api/posts/{d['id']}", None, u["token"])[0] for u in (other, author, author)]
    check("only the author deletes a draft, for good", s == [403, 204, 404], str(s))
    rejected = new_post(author, category, "Rejected " + uuid.uuid4().hex[:6])
    assert http("POST", f"/api/admin/posts/{rejected}/reject", {"version": version(admin, rejected), "reason": "no"}, admin["token"])[0] == 204
    s = [http("DELETE", f"/api/posts/{rejected}", None, author["token"])[0], http("GET", f"/api/admin/posts/{rejected}", token=admin["token"])[0]]
    check("a rejected post too", s == [204, 404], str(s))

    # ---- losing the page ----
    s = http("PATCH", f"/api/users/{author['id']}/ban", None, admin["token"])[0]
    seen = [page(author["name"]), page(author["name"], admin["token"])]
    check("a banned author is hidden, except from administrators", s == 200 and seen[0] == 404 and seen[1]["banned"], str(s))
    s = http("PATCH", f"/api/users/{author['id']}/unban", None, admin["token"])[0]
    check("... and back after the ban", s == 200 and page(author["name"]) != 404, str(s))
    assert set_role(admin, author, "READER") == 200
    check("a former author has no page", wait(lambda: page(author["name"]) == 404) and author["name"] not in listed())
    s, public, _ = http("GET", f"/api/posts/{post['slug']}")
    check("... their article stays, without a link", s == 200 and public["author"]["displayName"] == name
          and public["author"]["username"] is None, str(public.get("author")))

    failed = [r for r in results if not r[1]]
    print(f"\n{len(results) - len(failed)}/{len(results)} checks passed")
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
