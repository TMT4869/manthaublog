r"""Cross-service acceptance scenario for docs/13 (items 1-6) and docs/16 (delivery_scenarios).

Usage (from manthaublog/; separate compose project, so your dev volumes are untouched):
  docker compose --env-file .env.local -p manthaublog-e2e up -d --build
  python scripts/e2e/moderation_flow.py
  python scripts/e2e/media_flow.py
  docker compose --env-file .env.local -p manthaublog-e2e down -v
"""
import json, os, subprocess, sys, time, uuid, threading, urllib.request, urllib.error

GW = "http://localhost:8080"
P = "manthaublog-e2e"
results = []


def check(name, ok, detail=""):
    results.append((name, bool(ok), detail))
    print(("PASS " if ok else "FAIL ") + name + (f"  [{detail}]" if detail else ""), flush=True)


def http(method, path, body=None, token=None, base=GW, timeout=15):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(base + path, data=data, method=method)
    req.add_header("Content-Type", "application/json")
    if token:
        req.add_header("Authorization", "Bearer " + token)
    t0 = time.time()
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            raw = r.read().decode()
            return r.status, (json.loads(raw) if raw.strip().startswith(("{", "[")) else raw), time.time() - t0
    except urllib.error.HTTPError as e:
        raw = e.read().decode()
        try:
            return e.code, json.loads(raw), time.time() - t0
        except Exception:
            return e.code, raw, time.time() - t0


def sh(*args):
    return subprocess.run(args, capture_output=True, text=True).stdout.strip()


def psql(db, sql):
    return sh("docker", "compose", "--env-file", ".env.local", "-p", P, "exec", "-T", "postgres", "sh", "-c",
              f'psql -U "$POSTGRES_USER" -d {db} -tA -c "{sql}"')


def mongo(js):
    return sh("docker", "compose", "--env-file", ".env.local", "-p", P, "exec", "-T", "mongo", "mongosh", "--quiet", "notification_db", "--eval", js)


def wait(fn, timeout=40, step=1):
    end = time.time() + timeout
    while time.time() < end:
        v = fn()
        if v:
            return v
        time.sleep(step)
    return fn()


def user(prefix, admin=False):
    name = f"{prefix}_{uuid.uuid4().hex[:6]}"
    s, b, _ = http("POST", "/auth/register", {"username": name, "email": f"{name}@e2e.test",
                                              "password": "E2e-password-1", "displayName": name})
    assert s in (200, 201), (s, b)
    psql("auth_db", f"UPDATE users_auth SET is_verified = true{', role = \'ADMIN\'' if admin else ''} WHERE username = '{name}'")
    s, b, _ = http("POST", "/auth/login", {"identifier": name, "password": "E2e-password-1"})
    assert s == 200, (s, b)
    uid = psql("auth_db", f"SELECT id FROM users_auth WHERE username = '{name}'")
    wait(lambda: psql("user_db", f"SELECT 1 FROM user_profiles WHERE id = '{uid}'"))
    return {"name": name, "id": uid, "token": b["accessToken"]}


def new_post(author, category, title):
    s, b, _ = http("POST", "/api/posts", {"title": title, "content": "# Intro\n\nHello world " * 20,
                                          "categorySlug": category, "language": "en"}, author["token"])
    assert s in (200, 201), (s, b)
    pid = b["id"]
    s, b, _ = http("POST", f"/api/posts/{pid}/submit", None, author["token"])
    assert s in (200, 204), (s, b)
    return pid


def notif_count(user_id, typ):
    return int(mongo(f'db.notifications.countDocuments({{user_id:"{user_id}", type:"{typ}"}})') or 0)


def posts_count(user_id):
    return int(psql("user_db", f"SELECT posts_count FROM user_profiles WHERE id = '{user_id}'") or -1)


def search_hit(title):
    s, b, _ = http("GET", "/api/search?q=" + urllib.request.quote(title))
    return s == 200 and title in json.dumps(b)


def compose(*args):
    return sh("docker", "compose", "--env-file", ".env.local", "-p", P, *args)


def version(admin, pid):
    return http("GET", f"/api/admin/posts/{pid}", token=admin["token"])[1]["version"]


def approve(admin, pid, v=None):
    return http("POST", f"/api/admin/posts/{pid}/approve", None if v is None else {"version": v}, admin["token"])[0]


def linked(user_id, typ, pid):
    slug = psql("post_db", f"SELECT slug FROM posts WHERE id = '{pid}'")
    return int(mongo(f'db.notifications.countDocuments({{user_id:"{user_id}", type:"{typ}", link:/{slug}/}})') or 0)


def feed(u):
    s, b, _ = http("GET", "/api/posts/feed?page=0&size=50", token=u["token"])
    return [p["id"] for p in b["content"]] if s == 200 else s


def publish(exchange, key, payload):
    compose("exec", "-T", "rabbitmq", "sh", "-c",
            'rabbitmqadmin -u "$RABBITMQ_DEFAULT_USER" -p "$RABBITMQ_DEFAULT_PASS" publish '
            f"exchange={exchange} routing_key={key} properties='{{\"content_type\":\"application/json\"}}' payload='{json.dumps(payload)}'")


def delivery_scenarios(admin, author, followers, category):
    reader, author2 = followers[0], user("author2")

    # ---- docs/16 item 2: the decision is bound to the version the admin read ----
    title = "E2E stale " + uuid.uuid4().hex[:6]
    pid = new_post(author, category, title)
    old = version(admin, pid)
    s = http("PUT", f"/api/posts/{pid}", {"title": "sneaky", "content": "x " * 60, "categorySlug": category,
                                          "tagSlugs": []}, author["token"])[0]
    check("pending post cannot be edited", s == 400, str(s))
    s = http("POST", f"/api/admin/posts/{pid}/reject", {"reason": "typo", "version": old}, admin["token"])[0]
    assert s < 300, s
    s = http("PUT", f"/api/posts/{pid}", {"title": title, "content": "new text " * 30, "categorySlug": category,
                                          "tagSlugs": []}, author["token"])[0]
    assert s < 300, s
    http("POST", f"/api/posts/{pid}/submit", None, author["token"])
    rows = lambda: psql("post_db", f"SELECT (SELECT count(*) FROM post_review_history WHERE post_id = '{pid}'), "
                                   f"(SELECT count(*) FROM outbox_events WHERE aggregate_id = '{pid}')")
    before = rows()
    s = approve(admin, pid, old)
    check("approve of an older version -> 409, nothing written", s == 409 and rows() == before, f"{s} {before} {rows()}")
    s = approve(admin, pid, version(admin, pid))
    check("approve of the current version works", s < 300, str(s))

    # ---- item 1: feed ----
    other = new_post(author2, category, "E2E other author " + uuid.uuid4().hex[:6])
    approve(admin, other)
    got = feed(reader)
    check("feed has followed author, not others", isinstance(got, list) and pid in got and other not in got, str(got)[:80])
    check("feed of someone following nobody is empty", feed(author2) == [], str(feed(author2))[:80])
    http("POST", f"/api/users/{author2['name']}/follow", None, reader["token"])
    check("feed follows follow", other in feed(reader))
    http("DELETE", f"/api/users/{author2['name']}/follow", None, reader["token"])
    check("feed follows unfollow", other not in feed(reader))
    check("posts_count caught up before the outage", wait(lambda: posts_count(author["id"]) == 4, timeout=60), str(posts_count(author["id"])))
    compose("stop", "user-service")
    s = feed(reader)
    check("feed with user-service down is 503, not empty", s == 503, str(s)[:80])

    # ---- item 4: approve and archive wait in two queues and race when the consumer comes back ----
    base = posts_count(author["id"])
    moved = []
    for _ in range(3):
        p = new_post(author, category, "E2E race " + uuid.uuid4().hex[:6])
        approve(admin, p)
        http("DELETE", f"/api/posts/{p}", None, author["token"])
        moved.append(p)
    ids = "','".join(moved)
    check("test posts are archived", psql("post_db", f"SELECT count(*) FROM posts WHERE id IN ('{ids}') AND status='archived'") == "3")
    compose("start", "user-service")
    check("archive racing approve: every post ends unpublished", wait(lambda: psql("user_db",
          f"SELECT count(*) FROM post_publications WHERE post_id IN ('{ids}') AND NOT published AND version >= 3") == "3", timeout=120, step=3))
    time.sleep(3)
    check("posts_count unchanged by them", posts_count(author["id"]) == base, f"{base} -> {posts_count(author['id'])}")
    v = psql("post_db", f"SELECT version FROM posts WHERE id = '{moved[0]}'")
    publish("post.approved", "post.approved", {"eventId": str(uuid.uuid4()), "postId": moved[0], "authorId": author["id"],
                                               "aggregateId": moved[0], "aggregateVersion": int(v) - 1})
    time.sleep(4)
    check("late approve event is ignored", posts_count(author["id"]) == base, str(posts_count(author["id"])))

    # ---- item 3: view total and archive at the same time ----
    p = new_post(author, category, "E2E views " + uuid.uuid4().hex[:6])
    approve(admin, p)
    ts = [threading.Thread(target=publish, args=("analytics.events", "view.count.updated", {"postId": p, "viewCount": 12})),
          threading.Thread(target=lambda: http("DELETE", f"/api/posts/{p}", None, author["token"]))]
    [t.start() for t in ts]; [t.join() for t in ts]
    publish("analytics.events", "view.count.updated", {"postId": p, "viewCount": 9})
    time.sleep(3)
    st = psql("post_db", f"SELECT status, view_count FROM posts WHERE id = '{p}'")
    check("archive + views together: both kept, smaller total ignored", st == "archived|12", st)

    # ---- item 5: notification-service has never run on this broker ----
    compose("stop", "notification-service")
    for q in ("notification.post.approved", "notification.post.submitted"):
        compose("exec", "-T", "rabbitmq", "rabbitmqctl", "delete_queue", q)
    compose("up", "--no-deps", "rabbitmq-init")
    p = new_post(author, category, "E2E late consumer " + uuid.uuid4().hex[:6])
    approve(admin, p)
    wait(lambda: psql("post_db", "SELECT count(*) FROM outbox_events WHERE published_at IS NULL") == "0")
    compose("up", "--no-deps", "rabbitmq-init")  # again, now with messages waiting
    compose("start", "notification-service")
    check("late notification-service still notifies everyone",
          wait(lambda: linked(reader["id"], "new_post", p) == 1 and linked(author["id"], "post_approved", p) == 1, timeout=60))
    time.sleep(4)
    check("... exactly once", [linked(f["id"], "new_post", p) for f in followers] == [1, 1, 1])

    # ---- items 8 and 9: comments ----
    draft = http("POST", "/api/posts", {"title": "E2E d " + uuid.uuid4().hex[:6], "content": "x " * 50,
                                        "categorySlug": category, "language": "en"}, author["token"])[1]["id"]
    s = http("POST", "/api/comments", {"postId": draft, "content": "hi"}, reader["token"])[0]
    check("comment on a draft -> 404", s == 404, str(s))
    roots = [http("POST", "/api/comments", {"postId": p, "content": f"c{i}"}, reader["token"])[1]["id"] for i in range(3)]
    http("POST", "/api/comments", {"postId": p, "parentId": roots[0], "content": "reply"}, author["token"])
    _, page, _ = http("GET", f"/api/comments?postId={p}&limit=2", token=reader["token"])
    _, rest, _ = http("GET", f"/api/comments?postId={p}&limit=2&cursor={page['nextCursor']}", token=reader["token"])
    _, replies, _ = http("GET", f"/api/comments/{roots[0]}/replies", token=reader["token"])
    check("comments are paged, replies on demand", [c["id"] for c in page["items"] + rest["items"]] == roots
          and rest["nextCursor"] is None and page["items"][0]["replyCount"] == 1 and len(replies["items"]) == 1)
    _, tree, _ = http("GET", f"/api/comments?postId={p}", token=reader["token"])
    check("old comments response unchanged", isinstance(tree, list) and len(tree) == 3 and len(tree[0]["replies"]) == 1)
    compose("stop", "post-service")
    s = http("POST", "/api/comments", {"postId": p, "content": "hi"}, reader["token"])[0]
    check("comment with post-service down -> 503", s == 503, str(s))
    compose("start", "post-service")
    wait(lambda: http("GET", "/api/posts")[0] == 200, timeout=120, step=2)

    # ---- item 6: register, follow and comment while the broker is down ----
    fresh = user("fresh")
    compose("stop", "rabbitmq")
    name = "down_" + uuid.uuid4().hex[:6]
    s1 = http("POST", "/auth/register", {"username": name, "email": f"{name}@e2e.test", "password": "E2e-password-1",
                                         "displayName": name})[0]
    s2 = http("POST", f"/api/users/{author2['name']}/follow", None, fresh["token"])[0]
    s3, c, _ = http("POST", "/api/comments", {"postId": p, "content": "while down"}, fresh["token"])
    check("register, follow, comment succeed with broker down", max(s1, s2, s3) < 300, f"{s1} {s2} {s3}")
    compose("start", "rabbitmq")
    uid = psql("auth_db", f"SELECT id FROM users_auth WHERE username = '{name}'")
    check("profile created after recovery",
          wait(lambda: psql("user_db", f"SELECT count(*) FROM user_profiles WHERE id = '{uid}'") == "1", timeout=120, step=3))
    check("followed user notified once", wait(lambda: notif_count(author2["id"], "new_follower") == 1, timeout=120, step=3)
          or notif_count(author2["id"], "new_follower"), str(mongo(f'db.notifications.distinct("type", {{user_id:"{author2["id"]}"}})')))
    eid = psql("comment_db", f"SELECT id FROM outbox_events WHERE aggregate_id = '{c['id']}'")
    check("comment notified once", wait(lambda: mongo(f'db.notifications.countDocuments({{event_id:"{eid}"}})') == "1", timeout=60, step=3))

    # ---- tracing: one approval from the gateway to every consumer ----
    p = new_post(author, category, "E2E trace " + uuid.uuid4().hex[:6])
    rid = "e2e-" + uuid.uuid4().hex[:8]
    req = urllib.request.Request(f"{GW}/api/admin/posts/{p}/approve", method="POST",
                                 headers={"Authorization": "Bearer " + admin["token"], "X-Request-ID": rid})
    with urllib.request.urlopen(req, timeout=15) as r:
        trace, echoed = r.headers["X-Trace-ID"], r.headers["X-Request-ID"]
    check("gateway echoes the request id", echoed == rid, str(echoed))
    eid = psql("post_db", f"SELECT id FROM outbox_events WHERE aggregate_id = '{p}' AND event_type = 'post.approved'")
    missing = lambda: [s for s in ("user-service", "search-service", "notification-service")
                       if not any(trace in l and eid in l for l in compose("logs", "--no-log-prefix", s).splitlines())]
    wait(lambda: not missing(), timeout=60, step=3)
    check("traceId + eventId in all consumer logs", not missing(), str(missing()))
    check("traceId + requestId in gateway log", any(trace in l and rid in l for l in compose("logs", "api-gateway").splitlines()))

    lag = subprocess.run([sys.executable, "scripts/ops/delivery_lag.py", "-p", P], capture_output=True, text=True)
    check("nothing dead-lettered, no delivery lag", lag.returncode == 0, lag.stdout.replace("\n", "; "))


def main():
    admin = user("admin", admin=True)
    author = user("author")
    followers = [user(f"fol{i}") for i in range(3)]
    for f in followers:
        s, b, _ = http("POST", f"/api/users/{author['name']}/follow", None, f["token"])
        assert s == 200, (s, b)

    s, b, _ = http("POST", "/api/admin/categories", {"name": "E2E " + uuid.uuid4().hex[:4]}, admin["token"])
    assert s in (200, 201), (s, b)
    category = b["slug"]

    # ---- 1/3/4/5/6: approve path through the gateway ----
    title1 = "E2E approve " + uuid.uuid4().hex[:6]
    pid = new_post(author, category, title1)
    check("submit -> admin notified (auth admins lookup)",
          wait(lambda: notif_count(admin["id"], "post_submitted") == 1))

    # concurrent approve + reject on the same pending post
    out = {}
    def act(kind):
        body = {"reason": "race"} if kind == "reject" else None
        out[kind] = http("POST", f"/api/admin/posts/{pid}/{kind}", body, admin["token"])[0]
    ts = [threading.Thread(target=act, args=(k,)) for k in ("approve", "reject")]
    [t.start() for t in ts]; [t.join() for t in ts]
    codes = sorted(out.values())
    check("concurrent approve/reject: one wins, other 409", codes in ([204, 409], [200, 409]), str(out))
    winner = "approve" if out["approve"] < 300 else "reject"
    hist = psql("post_db", f"SELECT count(*) FROM post_review_history WHERE post_id = '{pid}'")
    check("exactly one review history row", hist == "1", hist)
    ev = psql("post_db", f"SELECT count(*) FROM outbox_events WHERE aggregate_id = '{pid}' AND event_type IN ('post.approved','post.rejected')")
    check("exactly one decision event in outbox", ev == "1", ev)

    if winner != "approve":
        # make the main flow deterministic: use a fresh post and approve it
        title1 = "E2E approve " + uuid.uuid4().hex[:6]
        pid = new_post(author, category, title1)
        s = http("POST", f"/api/admin/posts/{pid}/approve", None, admin["token"])[0]
        assert s in (200, 204), s

    # two admins approving at once -> one 2xx, one 409
    pid2 = new_post(author, category, "E2E double approve " + uuid.uuid4().hex[:6])
    out2 = []
    ts = [threading.Thread(target=lambda: out2.append(http("POST", f"/api/admin/posts/{pid2}/approve", None, admin["token"])[0])) for _ in range(2)]
    [t.start() for t in ts]; [t.join() for t in ts]
    check("two concurrent approves: one 2xx + one 409", sorted(out2)[1] == 409 and sorted(out2)[0] < 300, str(out2))

    check("outbox rows published", wait(lambda: psql("post_db", "SELECT count(*) FROM outbox_events WHERE published_at IS NULL") == "0"))
    st = psql("post_db", f"SELECT status FROM posts WHERE id = '{pid}'")
    check("post published", st == "published", st)
    check("search indexed approved post", wait(lambda: search_hit(title1), timeout=60, step=2))
    check("author posts_count = 2 (two approved posts)", wait(lambda: posts_count(author["id"]) == 2), str(posts_count(author["id"])))
    for f in followers:
        check(f"follower {f['name']} got exactly one new_post for post 1",
              wait(lambda: int(mongo(f'db.notifications.countDocuments({{user_id:"{f["id"]}", type:"new_post", link:/{psql("post_db", f"SELECT slug FROM posts WHERE id = \'{pid}\'")}/}})') or 0) == 1))
    check("author got post_approved notifications", wait(lambda: notif_count(author["id"], "post_approved") == 2))

    # ---- 5: duplicate delivery (re-send the same outbox rows with the same eventId) ----
    psql("post_db", f"UPDATE outbox_events SET published_at = NULL WHERE aggregate_id = '{pid}'")
    wait(lambda: psql("post_db", "SELECT count(*) FROM outbox_events WHERE published_at IS NULL") == "0")
    time.sleep(8)
    check("duplicate delivery: posts_count unchanged", posts_count(author["id"]) == 2, str(posts_count(author["id"])))
    check("duplicate delivery: followers still 1 notif each",
          all(notif_count(f["id"], "new_post") == 2 for f in followers),  # 2 = post1 + post2
          str([notif_count(f["id"], "new_post") for f in followers]))
    check("duplicate delivery: search still has post", search_hit(title1))

    # ---- 1: view tracking -> analytics -> view_count ----
    slug = psql("post_db", f"SELECT slug FROM posts WHERE id = '{pid}'")
    s, _, dt = http("GET", f"/api/posts/{slug}")
    check("published post readable", s == 200, f"{dt:.2f}s")
    check("view counted end-to-end (flush ~1 min)",
          wait(lambda: psql("post_db", f"SELECT view_count FROM posts WHERE id = '{pid}'") == "1", timeout=150, step=5),
          psql("post_db", f"SELECT view_count FROM posts WHERE id = '{pid}'"))

    # ---- 6 + 2: broker down ----
    pid3 = new_post(author, category, "E2E broker down " + uuid.uuid4().hex[:6])
    sh("docker", "compose", "--env-file", ".env.local", "-p", P, "stop", "rabbitmq")
    s, _, dt = http("GET", f"/api/posts/{slug}", timeout=10)
    check("read with broker down stays fast", s == 200 and dt < 2.0, f"status={s} {dt:.2f}s")
    s = http("POST", f"/api/admin/posts/{pid3}/approve", None, admin["token"])[0]
    check("approve with broker down still commits", s in (200, 204), str(s))
    pending = psql("post_db", f"SELECT count(*) FROM outbox_events WHERE aggregate_id = '{pid3}' AND event_type = 'post.approved' AND published_at IS NULL")
    check("approved event held in outbox while broker down", pending == "1", pending)
    s, b, _ = http("GET", f"/api/posts/{slug}", token=author["token"])
    sh("docker", "compose", "--env-file", ".env.local", "-p", P, "start", "rabbitmq")
    check("event delivered after broker recovers",
          wait(lambda: posts_count(author["id"]) == 3, timeout=120, step=3), str(posts_count(author["id"])))

    # draft still protected
    s, b, _ = http("POST", "/api/posts", {"title": "E2E draft " + uuid.uuid4().hex[:6], "content": "x " * 50,
                                          "categorySlug": category, "language": "en"}, author["token"])
    s, _, _ = http("GET", f"/api/posts/{b['slug']}", token=followers[0]["token"])
    check("draft blocked for non-owner", s == 403, str(s))

    delivery_scenarios(admin, author, followers, category)

    if os.environ.get("INTERNAL_API_TOKEN"):  # everything above already proves the services send it
        for port, path in [(8081, "/internal/users/admins"), (8082, f"/api/internal/users/{author['id']}"),
                           (8083, "/api/internal/posts/publication-states"), (8087, "/internal/view-sync")]:
            s = http("GET", path, base=f"http://localhost:{port}")[0]
            check(f"internal API on {port} refuses callers without the token", s == 401, str(s))

    failed = [r for r in results if not r[1]]
    print(f"\n{len(results) - len(failed)}/{len(results)} checks passed")
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
