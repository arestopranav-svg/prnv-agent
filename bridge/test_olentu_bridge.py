#!/usr/bin/env python3
"""Unit tests for OLENTU Update 9 Python loopback bridge (stdlib unittest)."""

from __future__ import annotations

import hashlib
import hmac
import http.client
import json
import os
import secrets
import shutil
import stat
import tempfile
import threading
import time
import unittest
from http.server import BaseHTTPRequestHandler, HTTPServer
from typing import Any, Dict, Optional, Tuple

import olentu_bridge as bridge


TEST_TOKEN = "unit_test_bridge_secret_token_9f8e7d6c5b4a3210_do_not_use"


def _post_raw(
    port: int,
    path: str,
    body_bytes: bytes,
    headers: Optional[Dict[str, str]] = None,
    host_header: Optional[str] = None,
) -> Tuple[int, Dict[str, str], bytes]:
    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=5)
    try:
        hdrs = {"Content-Type": "application/json"}
        if host_header is not None:
            hdrs["Host"] = host_header
        if headers:
            hdrs.update(headers)
        conn.putrequest("POST", path, skip_host=(host_header is not None))
        for k, v in hdrs.items():
            conn.putheader(k, v)
        conn.putheader("Content-Length", str(len(body_bytes)))
        conn.endheaders()
        conn.send(body_bytes)
        resp = conn.getresponse()
        data = resp.read()
        resp_headers = {k.lower(): v for k, v in resp.getheaders()}
        return resp.status, resp_headers, data
    finally:
        conn.close()


def _signed_call(
    port: int,
    path: str,
    payload: Dict[str, Any],
    token: str = TEST_TOKEN,
    client_nonce: Optional[str] = None,
    timestamp_ms: Optional[int] = None,
) -> Tuple[int, Dict[str, str], Dict[str, Any], bool]:
    cn = client_nonce or secrets.token_hex(16)
    ts = timestamp_ms if timestamp_ms is not None else bridge.now_ms()
    ch_body = json.dumps({"clientNonce": cn, "timestampMs": ts}, separators=(",", ":")).encode("utf-8")
    code, _, raw = _post_raw(port, "/v1/challenge", ch_body)
    if code != 200:
        return code, {}, json.loads(raw.decode("utf-8")), False
    ch = json.loads(raw.decode("utf-8"))
    sn = ch["serverNonce"]
    exp = ch["expiresAtMs"]
    expected_proof = bridge.hmac_hex(
        token.encode("utf-8"), bridge.challenge_proof_message(cn, sn, ts, exp)
    )
    proof_ok = hmac.compare_digest(expected_proof, ch["serverProof"])
    body = json.dumps(payload, separators=(",", ":")).encode("utf-8")
    sig = bridge.hmac_hex(token.encode("utf-8"), bridge.request_sig_message(cn, sn, path, body))
    rcode, rhdrs, rraw = _post_raw(
        port,
        path,
        body,
        headers={
            "X-Olentu-Client-Nonce": cn,
            "X-Olentu-Server-Nonce": sn,
            "X-Olentu-Signature": sig,
        },
    )
    expected_rsig = bridge.hmac_hex(
        token.encode("utf-8"), bridge.response_sig_message(cn, sn, path, rraw)
    )
    actual_rsig = rhdrs.get("x-olentu-response-signature", "")
    rsig_ok = hmac.compare_digest(expected_rsig, actual_rsig)
    return rcode, rhdrs, json.loads(rraw.decode("utf-8")), (proof_ok and rsig_ok)


def _base_job(**overrides) -> Dict[str, Any]:
    job: Dict[str, Any] = {
        "jobId": f"job_{secrets.token_hex(6)}",
        "jobType": "http_headers",
        "target": "https://example.com/",
        "httpMethod": "HEAD",
        "scopeSnapshot": [{"pattern": "*.example.com", "includeApex": True}],
        "exclusions": ["admin.example.com"],
        "redirectApprovedHosts": [],
        "allowedPorts": [80, 443],
        "allowListedPrivateTargets": False,
        "userAgent": "OLENTU-ScopeAudit/1.0 (+user:tester)",
        "rateLimitMs": 250,
        "maxRequests": 5,
        "expiresAtMs": bridge.now_ms() + 30_000,
    }
    job.update(overrides)
    return job


class MockTargetHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    request_count = 0
    count_lock = threading.Lock()

    def log_message(self, format, *args):
        return

    def do_GET(self):
        with self.count_lock:
            MockTargetHandler.request_count += 1
        if self.path == "/redirect-https":
            self.send_response(301)
            self.send_header("Location", "https://127.0.0.1/")
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        if self.path == "/redirect-evil":
            self.send_response(302)
            self.send_header("Location", "http://evil.net/")
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        if self.path == "/.env":
            self.send_response(200)
            self.send_header("Content-Type", "text/plain")
            self.send_header("Content-Length", "12")
            self.end_headers()
            self.wfile.write(b"SECRET=abc12")
            return
        if self.path == "/.well-known/security.txt":
            self.send_response(200)
            self.send_header("Content-Type", "text/plain")
            self.send_header("Content-Length", "10")
            self.end_headers()
            self.wfile.write(b"Contact: x")
            return
        self.send_response(200)
        self.send_header("Content-Type", "text/html")
        self.send_header("Server", "nginx/1.24.0")
        self.send_header("Strict-Transport-Security", "max-age=31536000")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("Set-Cookie", f"sessionid={TEST_TOKEN}; Path=/")
        self.send_header("Content-Length", "2")
        self.end_headers()
        self.wfile.write(b"ok")

    def do_HEAD(self):
        with self.count_lock:
            MockTargetHandler.request_count += 1
        self.send_response(200)
        self.send_header("Content-Type", "text/html")
        self.send_header("X-Frame-Options", "DENY")
        self.end_headers()


class OlentuBridgeTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmpdir = tempfile.mkdtemp(prefix="olentu_bridge_test_")
        self.server = bridge.OlentuBridgeServer(
            port=0,
            token=TEST_TOKEN,
            bridge_dir=self.tmpdir,
            resolver=lambda host, port: ["93.184.216.34"] if host.endswith("example.com") else ["198.51.100.5"],
        )
        self.port = self.server.bind_port
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()

    def tearDown(self) -> None:
        self.server.shutdown()
        self.server.server_close()
        self.thread.join(timeout=2)
        shutil.rmtree(self.tmpdir, ignore_errors=True)

    def test_rejects_origin_and_unexpected_host_headers(self) -> None:
        code, _, data = _post_raw(
            self.port,
            "/v1/challenge",
            json.dumps({"clientNonce": secrets.token_hex(16), "timestampMs": bridge.now_ms()}).encode(),
            headers={"Origin": "https://evil.example"},
        )
        self.assertEqual(code, 403)
        self.assertIn(b"Origin", data)

        code2, _, data2 = _post_raw(
            self.port,
            "/v1/challenge",
            json.dumps({"clientNonce": secrets.token_hex(16), "timestampMs": bridge.now_ms()}).encode(),
            host_header="evil.example",
        )
        self.assertEqual(code2, 403)
        self.assertIn(b"Host", data2)

    def test_rejects_oversized_request_and_non_loopback_bind(self) -> None:
        big = b'{"x":"' + (b"a" * (bridge.MAX_REQUEST_BYTES + 100)) + b'"}'
        code, _, _ = _post_raw(self.port, "/v1/challenge", big)
        self.assertEqual(code, 400)

        rc = bridge.main(["--host", "0.0.0.0", "--port", "8787"])
        self.assertEqual(rc, 2)

    def test_health_bidirectional_hmac_and_no_token_leak(self) -> None:
        code, _, body, sig_ok = _signed_call(self.port, "/v1/health", {"ping": "ok"})
        self.assertEqual(code, 200)
        self.assertTrue(sig_ok)
        self.assertTrue(body["ok"])
        self.assertNotIn(TEST_TOKEN, json.dumps(body))

    def test_wrong_token_rejected_and_impostor_proof_detected(self) -> None:
        wrong_token = "wrong_token_00000000000000000000000000000000"
        code, _, _, sig_ok = _signed_call(self.port, "/v1/health", {"ping": "ok"}, token=wrong_token)
        self.assertEqual(code, 401)
        self.assertFalse(sig_ok)

    def test_replay_and_tampered_body_rejected(self) -> None:
        cn = secrets.token_hex(16)
        ts = bridge.now_ms()
        ch_body = json.dumps({"clientNonce": cn, "timestampMs": ts}).encode()
        c, _, raw = _post_raw(self.port, "/v1/challenge", ch_body)
        self.assertEqual(c, 200)
        ch = json.loads(raw.decode())
        sn = ch["serverNonce"]

        # Tampered body fails HMAC verification
        signed_payload = json.dumps({"ping": "ok"}).encode()
        sig = bridge.hmac_hex(TEST_TOKEN.encode(), bridge.request_sig_message(cn, sn, "/v1/health", signed_payload))
        tampered = json.dumps({"ping": "evil"}).encode()
        code, _, _ = _post_raw(
            self.port,
            "/v1/health",
            tampered,
            headers={"X-Olentu-Client-Nonce": cn, "X-Olentu-Server-Nonce": sn, "X-Olentu-Signature": sig},
        )
        self.assertEqual(code, 401)

        # Replaying the exact same clientNonce in challenge is rejected
        c2, _, _ = _post_raw(self.port, "/v1/challenge", ch_body)
        self.assertEqual(c2, 401)

        # Expired timestamp is rejected
        old_ts = bridge.now_ms() - bridge.MAX_CLOCK_SKEW_MS - 10_000
        c3, _, _, _ = _signed_call(self.port, "/v1/health", {"ping": "ok"}, timestamp_ms=old_ts)
        self.assertEqual(c3, 401)

    def test_token_file_permissions_and_confinement(self) -> None:
        tok_path = os.path.join(self.tmpdir, ".token")
        with open(tok_path, "w", encoding="utf-8") as fh:
            fh.write(TEST_TOKEN + "\n")
        os.chmod(tok_path, 0o644)
        with self.assertRaises(ValueError):
            bridge.load_token_file(tok_path, self.tmpdir, enforce_perms=True)
        os.chmod(tok_path, 0o600)
        self.assertEqual(bridge.load_token_file(tok_path, self.tmpdir, enforce_perms=True), TEST_TOKEN)

        with self.assertRaises(ValueError):
            bridge.load_token_file(os.path.join(self.tmpdir, "..", "outside"), self.tmpdir, enforce_perms=True)

    def test_allowlist_rejections(self) -> None:
        # Unknown job type
        c, _, _, ok = _signed_call(self.port, "/v1/job", _base_job(jobType="shell_exec"))
        self.assertEqual(c, 400)
        self.assertTrue(ok)
        # Unknown extra field
        c, _, _, ok = _signed_call(self.port, "/v1/job", _base_job(command="id"))
        self.assertEqual(c, 400)
        self.assertTrue(ok)
        # Unknown checkName
        c, _, _, ok = _signed_call(
            self.port, "/v1/job", _base_job(jobType="scope_audit_check", checkName="shopify_graphql")
        )
        self.assertEqual(c, 400)
        self.assertTrue(ok)
        # Disallowed HTTP method
        c, _, _, ok = _signed_call(self.port, "/v1/job", _base_job(httpMethod="POST"))
        self.assertEqual(c, 400)
        self.assertTrue(ok)
        # Shell metacharacters / userinfo
        c, _, _, ok = _signed_call(self.port, "/v1/job", _base_job(target="https://user@example.com/;id"))
        self.assertEqual(c, 400)
        self.assertTrue(ok)
        # Overly broad wildcard
        c, _, _, ok = _signed_call(
            self.port, "/v1/job", _base_job(scopeSnapshot=[{"pattern": "*.com", "includeApex": True}])
        )
        self.assertEqual(c, 400)
        self.assertTrue(ok)

    def test_scope_exclusion_lookalike_private_and_dns_rebinding(self) -> None:
        # Exclusion wins over wildcard
        c, _, res, ok = _signed_call(self.port, "/v1/job", _base_job(jobType="dns_lookup", target="https://admin.example.com/"))
        self.assertEqual(c, 200)
        self.assertTrue(ok)
        self.assertEqual(res["status"], "INCONCLUSIVE")
        self.assertIn("excluded", res["error"].lower())

        # Lookalike domain blocked
        for bad in ("https://evilexample.com/", "https://example.com.evil.net/", "https://169.254.169.254/", "https://0x7f000001/"):
            c, _, res, ok = _signed_call(self.port, "/v1/job", _base_job(jobType="dns_lookup", target=bad))
            self.assertEqual(c, 200)
            self.assertTrue(ok)
            self.assertEqual(res["status"], "INCONCLUSIVE")

        # DNS rebinding to loopback blocked even if domain is in scope
        rebinding_srv = bridge.OlentuBridgeServer(
            port=0,
            token=TEST_TOKEN,
            bridge_dir=self.tmpdir,
            resolver=lambda host, port: ["127.0.0.1"],
        )
        t = threading.Thread(target=rebinding_srv.serve_forever, daemon=True)
        t.start()
        try:
            c, _, res, ok = _signed_call(rebinding_srv.bind_port, "/v1/job", _base_job(jobType="dns_lookup", target="https://example.com/"))
            self.assertEqual(c, 200)
            self.assertTrue(ok)
            self.assertEqual(res["status"], "INCONCLUSIVE")
            self.assertIn("private", res["error"].lower())
        finally:
            rebinding_srv.shutdown()
            rebinding_srv.server_close()
            t.join(timeout=2)

    def test_dns_lookup_succeeds_for_public_in_scope_target(self) -> None:
        c, _, res, ok = _signed_call(
            self.port, "/v1/job", _base_job(jobType="dns_lookup", target="https://sub.example.com/")
        )
        self.assertEqual(c, 200)
        self.assertTrue(ok)
        self.assertEqual(res["status"], "BASELINE")
        self.assertIn("93.184.216.34", res["evidence"])

    def test_expired_job_and_redaction_and_local_target_budget(self) -> None:
        # Expired job rejected
        c, _, _, ok = _signed_call(
            self.port, "/v1/job", _base_job(expiresAtMs=bridge.now_ms() - 1000)
        )
        self.assertEqual(c, 400)
        self.assertTrue(ok)

        # Redaction removes bridge token, cookies, emails, query tokens
        dirty = f"token={TEST_TOKEN} Set-Cookie: s=123 Bearer abcdef123456 user@example.com https://x.com/?key=supersecret"
        cleaned = bridge.redact(dirty, bridge_token=TEST_TOKEN)
        self.assertNotIn(TEST_TOKEN, cleaned)
        self.assertNotIn("supersecret", cleaned)
        self.assertNotIn("abcdef123456", cleaned)
        self.assertNotIn("user@example.com", cleaned)

        # Direct budget enforcement test with real local HTTP mock target (explicit allowListedPrivateTargets)
        MockTargetHandler.request_count = 0
        target_srv = HTTPServer(("127.0.0.1", 0), MockTargetHandler)
        tport = target_srv.server_address[1]
        tt = threading.Thread(target=target_srv.serve_forever, daemon=True)
        tt.start()
        try:
            gate = bridge.BridgeScopeGate(
                scope_entries=[("127.0.0.1", True)],
                exclusions=[],
                redirect_approved_hosts=[],
                allowed_ports=[tport],
                allow_listed_private=True,
            )
            budget = bridge.JobBudget(
                max_requests=2,
                rate_limit_ms=250,
                expires_at_ms=bridge.now_ms() + 10_000,
                deadline_mono=time.monotonic() + 10.0,
                cancel_event=threading.Event(),
            )
            net = bridge.TargetNetworkClient(gate, budget, "OLENTU-ScopeAudit/1.0 (+user:t)", TEST_TOKEN)
            # 1st request succeeds (GET)
            r1 = net.http_request("GET", f"http://127.0.0.1:{tport}/", require_https=False, max_body_bytes=0)
            self.assertTrue(r1["ok"])
            self.assertEqual(r1["statusCode"], 200)
            # Raw Set-Cookie discarded; only flags + name kept
            self.assertNotIn(TEST_TOKEN, json.dumps(r1))
            self.assertEqual(r1["cookies"][0]["name"], "sessionid")
            self.assertFalse(r1["cookies"][0]["secure"])
            # 2nd request redirects to evil.net -> blocked before sending hop 2!
            r2 = net.http_request("GET", f"http://127.0.0.1:{tport}/redirect-evil", require_https=False, follow_redirects=True, max_body_bytes=0)
            self.assertFalse(r2["ok"])
            self.assertEqual(budget.requests_used, 2)
            # 3rd request hits budget cap without touching target
            r3 = net.http_request("HEAD", f"http://127.0.0.1:{tport}/", require_https=False, max_body_bytes=0)
            self.assertFalse(r3["ok"])
            self.assertIn("budget", r3["error"].lower())
            self.assertEqual(MockTargetHandler.request_count, 2)
        finally:
            target_srv.shutdown()
            target_srv.server_close()
            tt.join(timeout=2)


if __name__ == "__main__":
    unittest.main()
