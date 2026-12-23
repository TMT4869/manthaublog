r"""Acceptance scenario for docs/19 step 5: author statistics and the monthly ranking, through the gateway.

Run against the full e2e stack (see moderation_flow.py for the commands). Takes 2-3 minutes: views reach
the database once a minute.
"""
import json, sys, urllib.request, uuid
from datetime import datetime, timedelta, timezone

sys.path.insert(0, __file__.rsplit("\\", 1)[0].rsplit("/", 1)[0])
from moderation_flow import GW, approve, check, http, new_post, publish, results, user, version, wait  # noqa: E402
from roles_flow import refreshed, set_role  # noqa: E402

VIETNAM = timezone(timedelta(hours=7))


def main():
    admin, a, b, c = user("admin", "ADMIN"), user("reader"), user("reader"), user("reader")
    ann, bob, cat = user("author"), user("author"), user("author")
    for x in (ann, bob, cat):
        assert set_role(admin, x, "AUTHOR") == 200
        refreshed(x)
    category = http("POST", "/api/admin/categories", {"name": "Stats " + uuid.uuid4().hex[:4]}, admin["token"])[1]["slug"]

    def published(x):
        pid = new_post(x, category, "Stats " + uuid.uuid4().hex[:6])
        assert approve(admin, pid, version(admin, pid)) == 204
        return pid, http("GET", f"/api/admin/posts/{pid}", token=admin["token"])[1]["slug"]

    def stats(x, month=""):
        s, body, _ = http("GET", f"/api/analytics/authors/{x['id']}/stats" + (f"?month={month}" if month else ""))
        assert s == 200, (s, body)
        return body

    def figures(x, month=""):
        s = stats(x, month)
        return s["totalViews"], s["uniqueReaders"], s["returningReaders"], s["rank"]

    # ---- real reads, this month ----
    (one, slug), (two, other) = published(ann), published(ann)
    this_month = datetime.now(VIETNAM).strftime("%Y-%m")
    check("an author nobody read has zeros", figures(ann) == (0, 0, 0, None) and stats(ann)["month"] == this_month)
    for reader in (None, a, b, ann):
        for _ in range(2):  # opening it again within 30 minutes is the same view
            assert http("GET", f"/api/posts/{slug}", token=reader and reader["token"])[0] == 200
    unread = urllib.request.Request(f"{GW}/api/posts/{other}", headers={"Purpose": "prefetch"})
    assert urllib.request.urlopen(unread).status == 200  # loaded for a link, not opened
    assert http("PUT", f"/api/me/history/{two}", token=c["token"])[0] == 204  # history is not a view

    # ---- fixed data of docs/19 in an earlier month, as post-service would have sent it ----
    old = "2025-03"
    x, y = str(uuid.uuid4()), str(uuid.uuid4())

    def view(author, reader, post, when):
        return {"eventId": str(uuid.uuid4()), "postId": post, "authorId": author["id"], "viewerId": reader and reader["id"],
                "ipHash": None if reader else "e2e", "referrer": None, "occurredAt": when}

    views = [view(ann, None, x, "2025-03-01T02:00:00Z"),
             view(ann, a, x, "2025-03-01T03:00:00Z"), view(ann, a, y, "2025-03-02T03:00:00Z"),
             view(ann, b, x, "2025-03-01T04:00:00Z"), view(ann, b, y, "2025-03-01T05:00:00Z"),
             view(ann, c, x, "2025-03-01T06:00:00Z"), view(ann, c, x, "2025-03-02T06:00:00Z"),
             # 23:30 on 31 March in Vietnam, and 00:30 on 1 April
             view(cat, a, x, "2025-03-31T16:30:00Z"), view(cat, a, y, "2025-03-31T17:30:00Z")]
    for author, readers in ((bob, (a,)), (cat, (b, c))):
        for reader in readers:
            views += [view(author, reader, x, "2025-03-05T03:00:00Z"), view(author, reader, y, "2025-03-06T03:00:00Z")]
    for v in views:
        publish("post.view.tracked", "post.view.tracked", v)
    publish("post.view.tracked", "post.view.tracked", views[2])  # delivered twice

    print("waiting for the flush ...", flush=True)
    wait(lambda: figures(ann)[0] >= 11 and figures(cat)[0] >= 6 and figures(bob)[0] >= 2, 100, 3)
    check("this month: guest, two readers and the author", figures(ann) == (11, 2, 0, None), str(figures(ann)))
    check("docs/19 data: 3 readers, 1 returned", figures(ann, old) == (11, 3, 1, stats(bob, old)["rank"]), str(figures(ann, old)))
    check("the month ends at midnight in Vietnam", (figures(cat, old)[1:3], figures(cat, "2025-04")[1:3]) == ((3, 2), (1, 0)),
          str((figures(cat, old), figures(cat, "2025-04"))))

    # ---- ranking ----
    listed, cursor = [], ""
    while cursor is not None:
        s, page, _ = http("GET", f"/api/analytics/authors/ranking?month={old}&limit=2" + (f"&cursor={cursor}" if cursor else ""))
        assert s == 200, (s, page)
        listed += page["items"]
        cursor = page["nextCursor"]
    ours = {i["authorId"]: i["rank"] for i in listed if i["authorId"] in (ann["id"], bob["id"], cat["id"])}
    check("the best author leads, a tie shares its rank", ours[cat["id"]] < ours[ann["id"]] == ours[bob["id"]]
          and len(listed) == len({i["authorId"] for i in listed}), str(sorted(ours.values())))
    raw = json.dumps(listed) + json.dumps(stats(ann, old))
    check("readers stay anonymous", not any(r["id"] in raw for r in (a, b, c)))
    s = http("GET", "/api/analytics/authors/ranking?month=2024-01")[1]
    check("an empty month is an empty list", (s["items"], s["nextCursor"]) == ([], None), str(s))
    s = [http("GET", "/api/analytics/authors/" + p)[0] for p in ("ranking?month=2025-13", "ranking?cursor=x", "x/stats")]
    check("bad input -> 400", s == [400] * 3, str(s))
    s = http("GET", f"/api/analytics/posts/{one}/stats")[0]
    check("statistics of one post need an account", s == 401, str(s))

    # ---- names for the ranking ----
    s = [p["id"] for p in http("GET", f"/api/authors?ids={ann['id']},{a['id']},{cat['id']}")[1]]
    check("author details in one call, authors only", sorted(s) == sorted([ann["id"], cat["id"]]), str(len(s)))

    # ---- delivered again after the flush ----
    for v in views[:3]:
        publish("post.view.tracked", "post.view.tracked", v)
    marker = view(bob, None, x, "2025-03-07T03:00:00Z")
    publish("post.view.tracked", "post.view.tracked", marker)
    print("waiting for the next flush ...", flush=True)
    wait(lambda: figures(bob)[0] == 3, 100, 3)
    check("a late duplicate changes nothing", (figures(ann)[0], figures(ann, old)[1:3], figures(bob)[0]) == (11, (3, 1), 3),
          str((figures(ann, old), figures(bob, old))))
    count = lambda: http("GET", f"/api/admin/posts/{one}", token=admin["token"])[1].get("viewCount")  # noqa: E731
    check("the article shows its own views", wait(lambda: count() == 4), str(count()))

    print(f"\n{sum(ok for _, ok, _ in results)}/{len(results)} checks passed")
    sys.exit(not all(ok for _, ok, _ in results))


if __name__ == "__main__":
    main()
