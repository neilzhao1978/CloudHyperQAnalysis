#!/usr/bin/env python3
"""Stub endpoint for HyperQ exam delivery.

Shows every delivery summary on the screen, logs request headers and received JSON at DEBUG level
in the log file, then acknowledges it the way the service expects:

    {"status": "OK", "examId": "<exam.id from the request>"}

Run it, then start the service with DELIVERY_ENDPOINT pointing at it:

    python scripts/delivery_stub.py --port 8090
    $env:DELIVERY_ENDPOINT = 'http://127.0.0.1:8090/exams'

Options let you exercise the service's retry handling: --token requires the
DELIVERY_TOKEN bearer token, --fail-first N answers HTTP 503 to the first N
deliveries, and --reply reject|error makes every delivery fail.

The log contains request headers (including tokens), patient details and signed download URLs; keep it private.
Uses only the Python standard library (Python 3.8 or newer).
"""
import argparse
import json
import logging
import sys
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

MAX_BODY_BYTES = 10 * 1024 * 1024
LOG = logging.getLogger("delivery-stub")


def configure_logging(log_file):
    log_file.parent.mkdir(parents=True, exist_ok=True)
    # Keep running if a redirected console cannot encode a patient name.
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(errors="replace")
    formatter = logging.Formatter("%(asctime)s %(levelname)s %(message)s")
    console = logging.StreamHandler(sys.stdout)
    console.setLevel(logging.INFO)
    file_log = logging.FileHandler(log_file, encoding="utf-8")
    file_log.setLevel(logging.DEBUG)
    for handler in (console, file_log):
        handler.setFormatter(formatter)
        LOG.addHandler(handler)
    LOG.setLevel(logging.DEBUG)


def summarize(payload):
    exam = payload.get("exam") or {}
    organization = exam.get("organization") or {}
    recording = payload.get("recording") or {}
    artifacts = payload.get("artifacts") or []
    lines = [
        f"  deliveryId   {payload.get('deliveryId')} (attempt {payload.get('attempt')})",
        f"  exam         {exam.get('id')} · {exam.get('type')}",
        f"  patient      {exam.get('patientName')} · {exam.get('sex')} · {exam.get('ageYears')} years",
        f"  exam time    {exam.get('examTime')} · completed {exam.get('completedAt')}",
        f"  organization {organization.get('name')} ({organization.get('id')})",
        f"  recording    {recording.get('id')} · {recording.get('analysisType')} · {recording.get('status')}"
        f" · uploaded by {recording.get('uploadedBy')}",
        f"  queued/sent  {payload.get('queuedAt')} / {payload.get('sentAt')}",
        f"  artifacts    {len(artifacts)}",
    ]
    for artifact in artifacts:
        lines.append(f"    - {str(artifact.get('role')):<18} {artifact.get('fileName')} ({artifact.get('sizeBytes')} bytes)")
    return lines


class DeliveryHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server_version = "HyperQDeliveryStub/1.0"

    def parse_request(self):
        accepted = super().parse_request()
        if accepted:
            LOG.debug("HTTP request headers for %s from %s:\n%s", self.requestline, self.client_address[0],
                      json.dumps(list(self.headers.items()), ensure_ascii=False, indent=2))
        return accepted

    def do_GET(self):
        self.send_json(200, {"status": "OK", "message": "HyperQ delivery stub is running. POST deliveries here."})

    def do_POST(self):
        stub = self.server.stub
        length = int(self.headers.get("Content-Length") or 0)
        if length > MAX_BODY_BYTES:
            LOG.warning("Rejected %s: body of %d bytes exceeds the stub limit", self.path, length)
            self.close_connection = True
            return self.send_json(413, {"status": "ERROR", "message": "Body too large for the stub."})
        body = self.rfile.read(length)
        with stub["lock"]:
            stub["count"] += 1
            number = stub["count"]
        if stub["token"] and self.headers.get("Authorization") != f"Bearer {stub['token']}":
            LOG.warning("Delivery #%d to %s rejected: missing or wrong bearer token", number, self.path)
            return self.send_json(401, {"status": "ERROR", "message": "Invalid delivery token."})
        try:
            payload = json.loads(body.decode("utf-8"))
            if not isinstance(payload, dict):
                raise ValueError("not a JSON object")
        except ValueError as error:
            LOG.warning("Delivery #%d to %s is not a JSON object (%s)", number, self.path, error)
            LOG.debug("Delivery #%d raw body:\n%s", number, body.decode("utf-8", errors="replace"))
            return self.send_json(400, {"status": "ERROR", "message": "Body is not a JSON object."})

        delivery_id = payload.get("deliveryId")
        with stub["lock"]:
            repeated = delivery_id in stub["seen"]
            stub["seen"].add(delivery_id)
        exam_id = (payload.get("exam") or {}).get("id")
        header = f"=== Delivery #{number}: POST {self.path} from {self.client_address[0]}"
        if repeated:
            header += " (repeat of a deliveryId already received)"
        LOG.info("%s\n%s", header, "\n".join(summarize(payload)))
        LOG.debug("Delivery #%d received JSON:\n%s", number, json.dumps(payload, ensure_ascii=False, indent=2))

        if number <= stub["fail_first"]:
            status, reply = 503, {"status": "ERROR", "message": f"Stub fails the first {stub['fail_first']} deliveries."}
        elif stub["reply"] == "reject":
            status, reply = 200, {"status": "ERROR", "message": stub["message"]}
        elif stub["reply"] == "error":
            status, reply = 500, {"status": "ERROR", "message": "Stub configured to answer HTTP 500."}
        else:
            status, reply = 200, {"status": "OK", "examId": exam_id}
        LOG.info("=== Delivery #%d replied HTTP %d %s", number, status, json.dumps(reply, ensure_ascii=False))
        self.send_json(status, reply)

    def send_json(self, status, body):
        data = json.dumps(body, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def log_message(self, format, *args):
        # The delivery blocks above already describe each request; keep the default access log quiet.
        pass


def main():
    parser = argparse.ArgumentParser(description="Stub endpoint that shows and logs HyperQ exam deliveries.")
    parser.add_argument("--host", default="127.0.0.1", help="address to listen on; 0.0.0.0 accepts other machines")
    parser.add_argument("--port", type=int, default=8090)
    parser.add_argument("--token", help="require this DELIVERY_TOKEN as 'Authorization: Bearer <token>'")
    parser.add_argument("--reply", choices=["ok", "reject", "error"], default="ok",
                        help="ok acknowledges; reject replies status ERROR; error replies HTTP 500")
    parser.add_argument("--message", default="Rejected by the delivery stub.", help="reason sent with --reply reject")
    parser.add_argument("--fail-first", type=int, default=0, metavar="N", help="answer HTTP 503 to the first N deliveries")
    parser.add_argument("--log", type=Path, default=Path("logs/delivery-stub.log"), help="log file (appended)")
    args = parser.parse_args()

    configure_logging(args.log)
    server = ThreadingHTTPServer((args.host, args.port), DeliveryHandler)
    server.stub = {"token": args.token, "reply": args.reply, "message": args.message, "fail_first": args.fail_first,
                   "count": 0, "seen": set(), "lock": threading.Lock()}
    host = "127.0.0.1" if args.host == "0.0.0.0" else args.host
    LOG.info("Delivery stub listening on http://%s:%d/ (reply=%s%s%s); logging to %s", args.host, args.port, args.reply,
             f", fail first {args.fail_first}" if args.fail_first else "", ", token required" if args.token else "",
             args.log.resolve())
    LOG.info("Set DELIVERY_ENDPOINT=http://%s:%d/exams%s, then start the service. Press Ctrl+C to stop.", host, args.port,
             " and DELIVERY_TOKEN to the same token" if args.token else "")
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()
        LOG.info("Delivery stub stopped.")


if __name__ == "__main__":
    main()
