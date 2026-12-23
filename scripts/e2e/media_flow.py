r"""Media acceptance scenario for docs/13 item 9 (safe delete while variants are generated).

Run against the full e2e stack (see moderation_flow.py for the commands).
Objects are checked through the bucket's public GetObject URL (200 = present, 404 = absent).
"""
import base64, json, struct, sys, time, uuid, zlib, urllib.request, urllib.error

sys.path.insert(0, __file__.rsplit("\\", 1)[0].rsplit("/", 1)[0])
from moderation_flow import user, check, results, http, wait  # noqa: E402

PUBLIC = "http://localhost:9000/media"
VARIANTS = ["thumbnail", "medium", "large"]


def png(w=1200, h=900):
    raw = b"".join(b"\x00" + bytes(c for x in range(w) for c in (x * 7 % 256, y * 5 % 256, 128)) for y in range(h))
    def chunk(t, d):
        return struct.pack(">I", len(d)) + t + d + struct.pack(">I", zlib.crc32(t + d) & 0xFFFFFFFF)
    return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", w, h, 8, 2, 0, 0, 0))
            + chunk(b"IDAT", zlib.compress(raw, 6)) + chunk(b"IEND", b""))


IMAGE = png()


def upload(token):
    boundary = uuid.uuid4().hex
    body = (f"--{boundary}\r\nContent-Disposition: form-data; name=\"file\"; filename=\"e2e.png\"\r\n"
            f"Content-Type: image/png\r\n\r\n").encode() + IMAGE + f"\r\n--{boundary}--\r\n".encode()
    req = urllib.request.Request("http://localhost:8080/api/media/upload", data=body, method="POST")
    req.add_header("Content-Type", f"multipart/form-data; boundary={boundary}")
    req.add_header("Authorization", "Bearer " + token)
    with urllib.request.urlopen(req, timeout=30) as r:
        return json.loads(r.read())["filename"]


def exists(uid, name):
    try:
        with urllib.request.urlopen(f"{PUBLIC}/{uid}/{name}", timeout=10) as r:
            return r.status == 200
    except urllib.error.HTTPError as e:
        return False if e.code in (403, 404) else None


def keys(filename):
    stem = filename.rsplit(".", 1)[0]
    return [filename] + [f"{v}_{stem}.jpg" for v in VARIANTS]


def main():
    u = user("media", "AUTHOR")
    uid = json.loads(base64.urlsafe_b64decode(u["token"].split(".")[1] + "==="))["sub"]

    # 1. normal upload -> original + 3 variants
    f1 = upload(u["token"])
    check("upload stores original", exists(uid, f1))
    check("worker writes all variants", wait(lambda: all(exists(uid, k) for k in keys(f1)[1:]), timeout=60, step=2),
          str({k: exists(uid, k) for k in keys(f1)}))

    # 2. delete -> everything gone; delete again is safe
    s, b, _ = http("DELETE", f"/api/media/{f1}", token=u["token"])
    check("delete returns 200", s == 200, f"{s} {b}")
    check("original and variants absent after delete", not any(exists(uid, k) for k in keys(f1)),
          str({k: exists(uid, k) for k in keys(f1)}))
    s, _, _ = http("DELETE", f"/api/media/{f1}", token=u["token"])
    check("repeated delete is safe (200)", s == 200, str(s))

    # 3. delete races the worker (job pending / in flight)
    for i in range(5):
        f = upload(u["token"])
        s, _, _ = http("DELETE", f"/api/media/{f}", token=u["token"])
        assert s == 200, s
        ok = wait(lambda: not any(exists(uid, k) for k in keys(f)), timeout=30, step=2)
        time.sleep(3)  # give a late worker the chance to (wrongly) recreate a variant
        check(f"race {i + 1}: nothing recreated after delete", ok and not any(exists(uid, k) for k in keys(f)),
              str({k: exists(uid, k) for k in keys(f)}))

    check("invalid filename rejected", http("DELETE", "/api/media/..", token=u["token"])[0] in (400, 404))

    failed = [r for r in results if not r[1]]
    print(f"\n{len(results) - len(failed)}/{len(results)} checks passed")
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
