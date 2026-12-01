#!/usr/bin/env python3
"""Fake intervals.icu for end-to-end runs of `cyclelab sync`.

Serves the FIT files in --fit-dir (as written by `cyclelab generate-sample`, named
sample_YYYY-MM-DD_<dow>.fit) as activities i1001, i1002, ... (newest first). Every other file is
served gzip-compressed. Extra fabricated activities:

  i9001  Run           (filtered by the client, must never be downloaded)
  i9002  EBikeRide     (filtered by the client)
  i9003  Ride, 403     (Strava-sourced)
  i9004  Ride, 429 with Retry-After: 1 on the first attempt, then the file of the newest ride (a duplicate)
  i9005  Ride, gzip header + garbage   (only with --corrupt-gzip)

Writes a request log (one JSON object per line) to --log.
"""
import argparse, base64, datetime as dt, gzip, json, os, re, sys
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse, parse_qs

ap = argparse.ArgumentParser()
ap.add_argument("--fit-dir", required=True)
ap.add_argument("--port", type=int, default=0)
ap.add_argument("--key", default="good-key")
ap.add_argument("--log", default=os.devnull)
ap.add_argument("--corrupt-gzip", action="store_true")
ap.add_argument("--port-file", help="write the bound port here")
args = ap.parse_args()

acts = {}  # id -> dict(type, start, body | status)
files = sorted((f for f in os.listdir(args.fit_dir) if re.match(r"sample_\d{4}-\d\d-\d\d_\d\.fit$", f)), reverse=True)
for i, f in enumerate(files):
    day = f[7:17]
    hour = 8 if f.endswith("_6.fit") else 17
    raw = open(os.path.join(args.fit_dir, f), "rb").read()
    acts[f"i{1001 + i}"] = {"type": "Ride", "start": f"{day}T{hour:02d}:30:00", "body": gzip.compress(raw) if i % 2 else raw}

newest = acts["i1001"]
recent = (dt.date.today() - dt.timedelta(days=2)).isoformat()
acts["i9001"] = {"type": "Run", "start": recent + "T07:00:00", "body": b"run"}
acts["i9002"] = {"type": "EBikeRide", "start": recent + "T07:10:00", "body": newest["body"]}
acts["i9003"] = {"type": "Ride", "start": recent + "T07:20:00", "status": 403}
acts["i9004"] = {"type": "Ride", "start": newest["start"], "body": newest["body"], "first": 429}
if args.corrupt_gzip:
    acts["i9005"] = {"type": "Ride", "start": recent + "T07:30:00", "body": b"\x1f\x8b\x08\x00\x00\x00\x00\x00\x00\x03" + b"garbage" * 50}
attempts = {}
log = open(args.log, "a", buffering=1)
want_auth = "Basic " + base64.b64encode(f"API_KEY:{args.key}".encode()).decode()


class H(BaseHTTPRequestHandler):
    def log_message(self, *a):
        pass

    def send(self, code, body=b"", headers=None):
        self.send_response(code)
        for k, v in (headers or {}).items():
            self.send_header(k, v)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        u = urlparse(self.path)
        if self.headers.get("Authorization") != want_auth:
            log.write(json.dumps({"path": u.path, "code": 401}) + "\n")
            return self.send(401, b'{"error":"Unauthorized"}')
        if u.path == "/api/v1/athlete/0/activities":
            q = parse_qs(u.query)
            lo, hi = q["oldest"][0], q["newest"][0]
            rows = [{"id": k, "type": a["type"], "start_date_local": a["start"]} for k, a in acts.items() if lo <= a["start"][:10] <= hi]
            log.write(json.dumps({"list": [lo, hi], "n": len(rows)}) + "\n")
            return self.send(200, json.dumps(rows).encode(), {"Content-Type": "application/json"})
        m = re.match(r"^/api/v1/activity/([^/]+)/file$", u.path)
        if m and m.group(1) in acts:
            aid = m.group(1); a = acts[aid]
            attempts[aid] = attempts.get(aid, 0) + 1
            code = a.get("status") or (a["first"] if attempts[aid] == 1 and "first" in a else 200)
            log.write(json.dumps({"download": aid, "code": code}) + "\n")
            if code == 429:
                return self.send(429, b"slow down", {"Retry-After": "1"})
            return self.send(code, a["body"] if code == 200 else b'{"error":"x"}')
        self.send(404, b"{}")


srv = ThreadingHTTPServer(("127.0.0.1", args.port), H)
if args.port_file:
    open(args.port_file, "w").write(str(srv.server_address[1]))
print(f"fake intervals.icu on http://127.0.0.1:{srv.server_address[1]} with {len(acts)} activities", file=sys.stderr)
srv.serve_forever()
