"""How far event delivery lags behind. Exit code 1 when a threshold is exceeded, so cron or a
monitoring agent can alert on it.

  python scripts/ops/delivery_lag.py [-p compose-project] [--max-outbox 60] [--max-view-sync 300] [--max-dlq 0]
"""
import argparse, json, os, subprocess, sys, urllib.request

OUTBOX = {"auth": 8081, "user": 8082, "post": 8083, "comment": 8084}


def get(url):
    token = os.environ.get("INTERNAL_API_TOKEN", "")
    req = urllib.request.Request(url, headers={"X-Internal-Token": token} if token else {})
    with urllib.request.urlopen(req, timeout=5) as r:
        return json.load(r)


def main():
    a = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    a.add_argument("-p", "--project")
    a.add_argument("--host", default="localhost")
    a.add_argument("--analytics-port", type=int, default=8087)
    a.add_argument("--max-outbox", type=float, default=60, help="seconds")
    a.add_argument("--max-view-sync", type=float, default=300, help="seconds")
    a.add_argument("--max-dlq", type=int, default=0, help="messages")
    a = a.parse_args()
    bad = False

    def report(name, limit, read):
        nonlocal bad
        try:
            value = read()
            ok = value <= limit
        except Exception as e:
            value, ok = f"unavailable ({type(e).__name__})", False
        bad |= not ok
        print(f"{'OK  ' if ok else 'HIGH'} {name}: {value} (max {limit})")

    for service, port in OUTBOX.items():
        report(f"{service} oldest unpublished event, s", a.max_outbox, lambda: get(
            f"http://{a.host}:{port}/actuator/metrics/outbox.oldest.pending.age")["measurements"][0]["value"])
    report("oldest view batch not sent, s", a.max_view_sync, lambda: round(get(
        f"http://{a.host}:{a.analytics_port}/internal/view-sync")["oldestPendingAgeSeconds"], 1))

    def dlq():
        cmd = ["docker", "compose", "--env-file", ".env.local", *(["-p", a.project] if a.project else []), "exec", "-T", "rabbitmq",
               "rabbitmqctl", "-q", "list_queues", "name", "messages", "--formatter", "json"]
        out = subprocess.run(cmd, capture_output=True, text=True, check=True).stdout
        return next(q["messages"] for q in json.loads(out) if q["name"] == "dlq.messages")

    report("dead-lettered messages", a.max_dlq, dlq)
    sys.exit(1 if bad else 0)


if __name__ == "__main__":
    main()
