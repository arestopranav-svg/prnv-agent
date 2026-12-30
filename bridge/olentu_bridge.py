#!/usr/bin/env python3
"""
OLENTU Update 9 — Local Loopback Linux Bridge Server (stdlib only).

Security guarantees:
- Binds strictly to 127.0.0.1 (refuses any non-loopback bind address).
- Rejects any request carrying an Origin header (blocks browser CSRF/requests).
- Rejects unexpected Host headers (allows only 127.0.0.1 or 127.0.0.1:<port>).
- Never transmits, prints, or logs the shared token.
- Bidirectional HMAC-SHA256 challenge-response with nonce, expiry, and replay protection
  signing the entire request body and entire response body.
- Strict job and field allowlists; no shell commands, subprocess, eval, exec, or caller paths/headers.
- Re-enforces scope snapshot, exclusions, redirect rules, DNS rebinding protection (IP-pinned
  connections with TLS SNI/hostname verification), rate limit, request budget, and expiry.
- Counts every real target request (including redirect hops and failed/timed-out attempts)
  against the job's request budget.
- Redacts tokens, cookies, credentials, emails, phone numbers, and query strings from outputs.
- Any file write (optional PID file) is confined strictly inside the bridge/ directory.
"""

from __future__ import annotations

import argparse
import datetime
import hashlib
import hmac
import http.client
import ipaddress
import json
import os
import re
import secrets
import signal
import socket
import ssl
import stat
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any, Dict, List, Optional, Set, Tuple
from urllib.parse import urljoin, urlparse

BRIDGE_VERSION = "1.0.0"
BIND_HOST = "127.0.0.1"
DEFAULT_PORT = 8787

MAX_REQUEST_BYTES = 16_384
MAX_OUTPUT_BYTES = 32_768
MAX_CONCURRENCY = 2
MAX_JOB_SECONDS = 25.0
SOCKET_TIMEOUT_SECONDS = 10.0
CHALLENGE_TTL_MS = 30_000
MAX_CLOCK_SKEW_MS = 60_000
MAX_PENDING_CHALLENGES = 128
MAX_USED_NONCES = 2_048
MIN_TOKEN_LENGTH = 32
MAX_REDIRECTS = 3
MAX_BODY_PREVIEW_BYTES = 1_024
MAX_RAW_HEADER_BYTES = 8_192
MAX_EVIDENCE_CHARS = 800
HARD_MAX_REQUESTS = 40
MIN_RATE_LIMIT_MS = 250
MAX_RATE_LIMIT_MS = 60_000
PROTO_PREFIX = "OLENTU_BRIDGE_V1"

ALLOWED_JOB_TYPES = frozenset(
    {"dns_lookup", "tls_certificate", "http_headers", "scope_audit_check"}
)
ALLOWED_HTTP_METHODS = frozenset({"GET", "HEAD"})
ALLOWED_SCOPE_AUDIT_CHECKS = frozenset(
    {
        "https_redirect",
        "security_headers",
        "cookie_flags",
        "tls_certificate",
        "cors_policy",
        "server_disclosure",
        "exposed_files",
        "security_txt",
    }
)
ALLOWED_JOB_FIELDS = frozenset(
    {
        "jobId",
        "jobType",
        "target",
        "httpMethod",
        "checkName",
        "scopeSnapshot",
        "exclusions",
        "redirectApprovedHosts",
        "allowedPorts",
        "allowListedPrivateTargets",
        "userAgent",
        "rateLimitMs",
        "maxRequests",
        "expiresAtMs",
    }
)
ALLOWED_SCOPE_ENTRY_FIELDS = frozenset({"pattern", "includeApex"})
ALLOWED_CHALLENGE_FIELDS = frozenset({"clientNonce", "timestampMs"})
ALLOWED_CANCEL_FIELDS = frozenset({"jobId"})
ALLOWED_HEALTH_FIELDS = frozenset({"ping"})

EXPOSED_PATHS = (
    "/.env",
    "/.git/config",
    "/backup.zip",
    "/config.php.bak",
    "/.DS_Store",
    "/wp-config.php.bak",
    "/phpinfo.php",
    "/server-status",
    "/.htpasswd",
    "/swagger.json",
)

BROAD_MULTI_LABEL_SUFFIXES = frozenset(
    {
        "co.uk", "org.uk", "gov.uk", "ac.uk", "me.uk", "net.uk", "ltd.uk", "plc.uk",
        "com.au", "net.au", "org.au", "edu.au", "gov.au",
        "co.in", "net.in", "org.in", "gov.in", "ac.in", "edu.in",
        "co.jp", "ne.jp", "or.jp", "ac.jp", "go.jp",
        "com.br", "net.br", "org.br", "gov.br",
        "com.mx", "co.nz", "co.za", "com.sg", "com.hk", "com.cn", "co.kr",
        "com.tr", "com.ar", "com.my", "com.ph", "co.id", "co.th", "com.vn",
        "com.ua", "com.pl", "com.es", "com.pt", "com.eg", "com.ng",
        "eu.org", "github.io", "gitlab.io", "netlify.app", "vercel.app",
        "herokuapp.com", "amazonaws.com", "cloudfront.net", "azurewebsites.net",
        "myshopify.com", "shopify.com",
    }
)

REDIRECT_STATUSES = frozenset({301, 302, 303, 307, 308})
SESSION_COOKIE_TERMS = ("session", "sess", "auth", "token", "jwt", "sid", "login")
EVIL_ORIGIN = "https://evil.example"
MIN_CERT_EXPIRY_DAYS = 14
CROSS_HOST_SENSITIVE_HEADERS = frozenset(
    {"authorization", "proxy-authorization", "cookie", "x-shopify-access-token", "x-api-key", "x-auth-token"}
)

_NONCE_HEX_RE = re.compile(r"^[0-9a-f]{32,64}$")
_JOB_ID_RE = re.compile(r"^[A-Za-z0-9._\-]{4,64}$")
_VALID_DOMAIN_RE = re.compile(r"^(?:[a-z0-9](?:[a-z0-9\-]{0,61}[a-z0-9])?\.)+[a-z0-9\-]{2,63}$")
_CANONICAL_IPV4_RE = re.compile(
    r"^(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)(?:\.(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)){3}$"
)
_HEX_OR_SINGLE_INT_RE = re.compile(r"^(?:0x[0-9a-f]+|\d+)$", re.IGNORECASE)
_NUM_OR_HEX_LABELS_RE = re.compile(
    r"^(?:0x[0-9a-f]+|\d+)(?:\.(?:0x[0-9a-f]+|\d+)){0,3}$", re.IGNORECASE
)
_DANGEROUS_ENCODED_RE = re.compile(r"%(?:40|5c|00|0d|0a|20|09)", re.IGNORECASE)
_VERSION_RE = re.compile(r"(?:/|\s|v)\d+(?:\.\d+)+|\b\d+\.\d+(?:\.\d+)?\b", re.IGNORECASE)

# Redaction patterns
_USERINFO_URL_RE = re.compile(r"(https?://)[^/@\s]+@", re.IGNORECASE)
_HEADER_SECRET_RE = re.compile(
    r"(?im)\b(set-cookie|cookie|authorization|proxy-authorization|x-shopify-access-token|x-api-key|x-auth-token)\s*:\s*[^\r\n]+"
)
_AUTH_SCHEME_RE = re.compile(r"(?i)\b(bearer|basic|token)\s+[A-Za-z0-9._\-+/=]{6,}")
_KNOWN_TOKEN_RE = re.compile(
    r"\b(?:AIza[0-9A-Za-z\-_]{20,}|gsk_[A-Za-z0-9]{16,}|sk-or-v1-[A-Za-z0-9]{16,}|"
    r"sk-[A-Za-z0-9\-_]{16,}|ghp_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,}|"
    r"AKIA[0-9A-Z]{16}|shp(?:at|ca|ss|pa|ui)_[A-Za-z0-9]{12,})\b"
)
_JWT_RE = re.compile(r"\beyJ[A-Za-z0-9_\-]{8,}\.[A-Za-z0-9_\-]{8,}\.[A-Za-z0-9_\-]{8,}\b")
_QUERY_SECRET_RE = re.compile(
    r"(?i)([?&](?:token|key|api_key|apikey|access_token|secret|password|sig|signature|auth|session|code)=)[^&#\s]+"
)
_KV_SECRET_RE = re.compile(
    r"""(?i)\b(api[_-]?key|client[_-]?secret|access[_-]?token|refresh[_-]?token|auth[_-]?token|"""
    r"""session[_-]?id|password|passwd|pwd|secret|token|cookie|sid|jwt|otp|cvv|ssn)\s*([:=])\s*(?:"[^"]*"|'[^']*'|[^\s;,&]+)"""
)
_EMAIL_RE = re.compile(r"\b[A-Za-z0-9._%+\-]+@[A-Za-z0-9.\-]+\.[A-Za-z]{2,}\b")
_PHONE_RE = re.compile(r"(?<![\w.])(?:\+?\d{1,3}[\s\-.]?)?(?:\(\d{2,4}\)|\d{2,4})[\s\-.]\d{3,4}[\s\-.]\d{3,4}(?![\w.])")
_LONG_HEX_RE = re.compile(r"\b[0-9a-fA-F]{32,}\b")
_CTRL_CHAR_RE = re.compile(r"[\x00-\x08\x0B\x0C\x0E-\x1F\x7F]")


def now_ms() -> int:
    return int(time.time() * 1000)


def sha256_hex(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def hmac_hex(token_bytes: bytes, message: str) -> str:
    return hmac.new(token_bytes, message.encode("utf-8"), hashlib.sha256).hexdigest()


def challenge_proof_message(client_nonce: str, server_nonce: str, timestamp_ms: int, expires_at_ms: int) -> str:
    return f"{PROTO_PREFIX}\nCHALLENGE_RESPONSE\n{client_nonce}\n{server_nonce}\n{timestamp_ms}\n{expires_at_ms}"


def request_sig_message(client_nonce: str, server_nonce: str, path: str, body_bytes: bytes) -> str:
    return f"{PROTO_PREFIX}\nREQUEST\n{client_nonce}\n{server_nonce}\n{path}\n{sha256_hex(body_bytes)}"


def response_sig_message(client_nonce: str, server_nonce: str, path: str, body_bytes: bytes) -> str:
    return f"{PROTO_PREFIX}\nRESPONSE\n{client_nonce}\n{server_nonce}\n{path}\n{sha256_hex(body_bytes)}"


def redact(raw: str, bridge_token: str = "", max_chars: int = MAX_EVIDENCE_CHARS) -> str:
    if not raw:
        return ""
    s = str(raw)
    if bridge_token and len(bridge_token) >= 8:
        s = s.replace(bridge_token, "[redacted-bridge-token]")
    s = _USERINFO_URL_RE.sub(r"\1[redacted]@", s)
    s = _HEADER_SECRET_RE.sub(lambda m: f"{m.group(1)}: [redacted]", s)
    s = _KNOWN_TOKEN_RE.sub("[redacted-key]", s)
    s = _JWT_RE.sub("[redacted-jwt]", s)
    s = _AUTH_SCHEME_RE.sub(lambda m: f"{m.group(1)} [redacted]", s)
    s = _QUERY_SECRET_RE.sub(lambda m: f"{m.group(1)}[redacted]", s)
    s = _KV_SECRET_RE.sub(lambda m: f"{m.group(1)}{m.group(2)}[redacted]", s)
    s = _EMAIL_RE.sub("[redacted-email]", s)
    s = _PHONE_RE.sub("[redacted-phone]", s)
    s = _LONG_HEX_RE.sub("[redacted-hex]", s)
    s = _CTRL_CHAR_RE.sub(" ", s)
    s = re.sub(r"[ \t]+", " ", s).strip()
    if max_chars > 0 and len(s) > max_chars:
        s = s[: max(1, max_chars - 3)] + "..."
    return s


def safe_url_for_log(raw_url: str, bridge_token: str = "") -> str:
    no_user = _USERINFO_URL_RE.sub(r"\1[redacted]@", str(raw_url).strip())
    no_query = no_user.split("?", 1)[0].split("#", 1)[0]
    return redact(no_query, bridge_token=bridge_token, max_chars=160)


def contains_dangerous_chars(text: str) -> bool:
    if "@" in text or "\\" in text:
        return True
    if _DANGEROUS_ENCODED_RE.search(text):
        return True
    for ch in text:
        code = ord(ch)
        if code <= 0x20 or code == 0x7F:
            return True
    return False


def is_obfuscated_ip(host: str) -> bool:
    h = host.strip().rstrip(".")
    if not h or ":" in h:
        return False
    if _HEX_OR_SINGLE_INT_RE.match(h):
        return True
    if _NUM_OR_HEX_LABELS_RE.match(h):
        parts = h.split(".")
        if len(parts) != 4:
            return True
        for p in parts:
            if p.lower().startswith("0x"):
                return True
            if len(p) > 1 and p.startswith("0"):
                return True
    return False


def is_ip_literal(host: str) -> bool:
    try:
        ipaddress.ip_address(host)
        return True
    except ValueError:
        return False


def normalize_hostname(raw: str) -> Optional[str]:
    trimmed = raw.strip().rstrip(".")
    if not trimmed or contains_dangerous_chars(trimmed):
        return None
    if trimmed.startswith("[") and trimmed.endswith("]"):
        trimmed = trimmed[1:-1]
    if ":" in trimmed:
        try:
            return str(ipaddress.IPv6Address(trimmed)).lower()
        except ValueError:
            return None
    if _CANONICAL_IPV4_RE.match(trimmed):
        return trimmed
    try:
        ascii_host = trimmed.encode("idna").decode("ascii").lower().rstrip(".")
    except (UnicodeError, ValueError):
        return None
    if not ascii_host or len(ascii_host) > 253 or ".." in ascii_host:
        return None
    if ascii_host == "localhost":
        return ascii_host
    if _VALID_DOMAIN_RE.match(ascii_host):
        return ascii_host
    return None


def is_overly_broad_wildcard(pattern: str) -> bool:
    s = pattern.strip().lower().rstrip(".")
    if not s.startswith("*."):
        return False
    base = s[2:]
    if not base or "*" in base:
        return True
    labels = [x for x in base.split(".") if x]
    if len(labels) < 2:
        return True
    return base in BROAD_MULTI_LABEL_SUFFIXES


def normalize_pattern(raw: str) -> Optional[str]:
    s = str(raw).strip().lower()
    if not s:
        return None
    if "://" in s:
        if contains_dangerous_chars(s):
            return None
        parsed = urlparse(s)
        s = parsed.hostname or ""
    else:
        s = s.split("/", 1)[0].split("?", 1)[0].split("#", 1)[0]
    s = s.rstrip(".")
    if not s or contains_dangerous_chars(s):
        return None
    if s.startswith("*."):
        base = normalize_hostname(s[2:])
        if not base or is_ip_literal(base):
            return None
        return f"*.{base}"
    return normalize_hostname(s)


def matches_whole_label(host: str, pattern: str, include_apex: bool = True) -> bool:
    if not host or not pattern:
        return False
    if pattern.startswith("*."):
        if is_overly_broad_wildcard(pattern):
            return False
        base = pattern[2:]
        if include_apex and host == base:
            return True
        return host.endswith("." + base) and len(host) > len(base) + 1
    return host == pattern


def is_non_public_ip(ip_str: str) -> bool:
    try:
        addr = ipaddress.ip_address(ip_str)
    except ValueError:
        return True
    if (
        addr.is_loopback
        or addr.is_private
        or addr.is_link_local
        or addr.is_multicast
        or addr.is_reserved
        or addr.is_unspecified
    ):
        return True
    if isinstance(addr, ipaddress.IPv4Address):
        b0, b1 = addr.packed[0], addr.packed[1]
        if b0 == 0:
            return True
        if b0 == 100 and 64 <= b1 <= 127:  # CGNAT
            return True
        if b0 == 169 and b1 == 254:  # cloud metadata
            return True
        if b0 == 198 and b1 in (18, 19):  # benchmarking
            return True
    return False


def is_local_hostname(host: str) -> bool:
    return host == "localhost" or host.endswith(".localhost") or host.endswith(".local")


def _split_authority_host_port(authority: str) -> Optional[Tuple[str, Optional[int]]]:
    if not authority:
        return None
    if authority.startswith("["):
        close = authority.find("]")
        if close <= 1:
            return None
        host = authority[: close + 1]
        rest = authority[close + 1 :]
        if not rest:
            return host, None
        if not rest.startswith(":"):
            return None
        port_s = rest[1:]
        if not port_s.isdigit():
            return None
        port = int(port_s)
        return (host, port) if 1 <= port <= 65535 else None
    colon = authority.find(":")
    if colon < 0:
        return authority, None
    if authority.find(":", colon + 1) >= 0:
        return None
    host = authority[:colon]
    port_s = authority[colon + 1 :]
    if not port_s.isdigit():
        return None
    port = int(port_s)
    return (host, port) if 1 <= port <= 65535 else None


class BridgeScopeGate:
    def __init__(
        self,
        scope_entries: List[Tuple[str, bool]],
        exclusions: List[str],
        redirect_approved_hosts: List[str],
        allowed_ports: List[int],
        allow_listed_private: bool,
        resolver=None,
    ) -> None:
        self.scope_entries: List[Tuple[str, bool]] = []
        for pat, inc_apex in scope_entries:
            norm = normalize_pattern(pat)
            if norm and not is_overly_broad_wildcard(norm):
                self.scope_entries.append((norm, bool(inc_apex)))
        self.exclusions: List[str] = [
            n for e in exclusions if (n := normalize_pattern(e)) is not None
        ]
        self.redirect_hosts: Set[str] = set()
        for h in redirect_approved_hosts:
            trimmed = str(h).strip()
            if trimmed.startswith("*."):
                continue
            norm = normalize_pattern(trimmed)
            if norm and not norm.startswith("*."):
                self.redirect_hosts.add(norm)
        valid_ports = [int(p) for p in allowed_ports if isinstance(p, int) and 1 <= p <= 65535]
        self.allowed_ports: Set[int] = set(valid_ports) if valid_ports else {80, 443}
        self.allow_listed_private = bool(allow_listed_private)
        self._resolver = resolver or default_resolve_ips

    def check_url(
        self,
        raw_url: str,
        require_https: bool = False,
        allow_redirect_only: bool = False,
    ) -> Tuple[bool, str, Optional[Dict[str, Any]]]:
        if not self.scope_entries:
            return False, "No valid in-scope entries in job snapshot.", None
        raw = str(raw_url).strip()
        if not raw:
            return False, "Empty target URL.", None
        if contains_dangerous_chars(raw):
            return False, "URL contains blocked characters (userinfo/@, backslash, whitespace, or control chars).", None
        with_scheme = raw if "://" in raw else f"https://{raw}"
        parsed = urlparse(with_scheme)
        scheme = (parsed.scheme or "").lower()
        if scheme not in ("http", "https"):
            return False, f"Blocked scheme '{scheme}' (only http/https allowed).", None
        if require_https and scheme != "https":
            return False, f"HTTPS is required (got '{scheme}').", None
        if parsed.username is not None or parsed.password is not None or "@" in parsed.netloc:
            return False, "Userinfo (user@host) is blocked.", None
        hp = _split_authority_host_port(parsed.netloc)
        if hp is None:
            return False, "Could not parse host and port from URL.", None
        raw_host, explicit_port = hp
        port = explicit_port if explicit_port is not None else (443 if scheme == "https" else 80)
        if port not in self.allowed_ports:
            return False, f"Port {port} is not in allowed ports.", None
        path = parsed.path or "/"
        if parsed.query:
            path = f"{path}?{parsed.query}"
        ok, reason, info = self.check_host(raw_host, scheme, port, require_https, allow_redirect_only)
        if not ok or info is None:
            return False, reason, None
        info["path"] = path
        return True, reason, info

    def check_host(
        self,
        raw_host: str,
        scheme: str = "https",
        port: int = 443,
        require_https: bool = True,
        allow_redirect_only: bool = False,
    ) -> Tuple[bool, str, Optional[Dict[str, Any]]]:
        if not self.scope_entries:
            return False, "No valid in-scope entries in job snapshot.", None
        if contains_dangerous_chars(raw_host):
            return False, "Invalid hostname characters.", None
        unbracketed = raw_host[1:-1] if raw_host.startswith("[") and raw_host.endswith("]") else raw_host
        if not unbracketed:
            return False, "Empty hostname.", None
        if is_obfuscated_ip(unbracketed):
            return False, f"Obfuscated IP literal '{unbracketed}' is blocked.", None
        norm = normalize_hostname(unbracketed)
        if not norm:
            return False, "Hostname could not be normalized.", None
        if require_https and scheme != "https":
            return False, "HTTPS required.", None
        if port not in self.allowed_ports:
            return False, f"Port {port} is not allowed.", None

        # Exclusions ALWAYS win.
        for ex in self.exclusions:
            if matches_whole_label(norm, ex, include_apex=True):
                return False, f"Host '{norm}' matches excluded pattern '{ex}'.", None

        is_ip = is_ip_literal(norm)
        matched_entry: Optional[Tuple[str, bool]] = None
        for pat, inc_apex in self.scope_entries:
            if is_ip:
                if pat == norm:
                    matched_entry = (pat, inc_apex)
                    break
            elif matches_whole_label(norm, pat, include_apex=inc_apex):
                matched_entry = (pat, inc_apex)
                break

        if matched_entry is not None:
            explicit_priv = is_ip and self.allow_listed_private and matched_entry[0] == norm
            if is_ip:
                if is_non_public_ip(norm) and not explicit_priv:
                    return False, f"Private/local/metadata IP '{norm}' is blocked.", None
            else:
                if is_local_hostname(norm) and not self.allow_listed_private:
                    return False, f"Local hostname '{norm}' is blocked.", None
            return True, "in_scope", {
                "host": norm,
                "scheme": scheme,
                "port": port,
                "explicitPrivateIp": explicit_priv,
                "isRedirectOnly": False,
            }

        if allow_redirect_only and not is_ip and norm in self.redirect_hosts:
            if is_local_hostname(norm) and not self.allow_listed_private:
                return False, f"Local hostname '{norm}' is blocked.", None
            return True, "redirect_only", {
                "host": norm,
                "scheme": scheme,
                "port": port,
                "explicitPrivateIp": False,
                "isRedirectOnly": True,
            }

        if not is_ip and norm in self.redirect_hosts:
            return False, f"Host '{norm}' is follow-only redirect host, not a test target.", None
        return False, f"Host '{norm}' is not in the signed scope snapshot.", None

    def resolve_and_validate(self, host: str, port: int, explicit_private: bool) -> Tuple[bool, str, List[str]]:
        if is_ip_literal(host):
            if is_non_public_ip(host) and not explicit_private:
                return False, f"Private/local/metadata IP '{host}' is blocked.", []
            return True, "ok", [host]
        try:
            ips = self._resolver(host, port)
        except OSError as exc:
            return False, f"DNS lookup failed ({exc.__class__.__name__}).", []
        if not ips:
            return False, "DNS lookup returned no addresses.", []
        for ip in ips:
            if is_non_public_ip(ip) and not explicit_private:
                return False, f"Host '{host}' resolved to private/local/metadata address.", []
        return True, "ok", ips


def default_resolve_ips(host: str, port: int) -> List[str]:
    infos = socket.getaddrinfo(host, port, type=socket.SOCK_STREAM)
    seen: List[str] = []
    for info in infos:
        ip = info[4][0]
        if ip not in seen:
            seen.append(ip)
    return seen


class BridgeChallengeStore:
    def __init__(self, clock_ms=now_ms) -> None:
        self._lock = threading.Lock()
        self._clock_ms = clock_ms
        # client_nonce -> (server_nonce, expires_at_ms)
        self._pending: Dict[str, Tuple[str, int]] = {}
        # nonce -> expires_at_ms (used nonces for replay protection)
        self._used: Dict[str, int] = {}

    def _prune_locked(self, now: int) -> None:
        for k in [k for k, (_, exp) in self._pending.items() if exp < now]:
            self._pending.pop(k, None)
        for k in [k for k, exp in self._used.items() if exp < now]:
            self._used.pop(k, None)
        while len(self._pending) > MAX_PENDING_CHALLENGES:
            oldest = next(iter(self._pending))
            self._pending.pop(oldest, None)
        while len(self._used) > MAX_USED_NONCES:
            oldest = next(iter(self._used))
            self._used.pop(oldest, None)

    def issue(self, client_nonce: str, timestamp_ms: int) -> Tuple[bool, str, Optional[Dict[str, Any]]]:
        if not isinstance(client_nonce, str) or not _NONCE_HEX_RE.match(client_nonce):
            return False, "Invalid clientNonce format.", None
        if not isinstance(timestamp_ms, int) or isinstance(timestamp_ms, bool):
            return False, "Invalid timestampMs.", None
        now = self._clock_ms()
        if abs(now - timestamp_ms) > MAX_CLOCK_SKEW_MS:
            return False, "Challenge timestamp outside allowed clock skew.", None
        with self._lock:
            self._prune_locked(now)
            if client_nonce in self._used or client_nonce in self._pending:
                return False, "Replayed clientNonce rejected.", None
            server_nonce = secrets.token_hex(16)
            expires_at_ms = now + CHALLENGE_TTL_MS
            self._pending[client_nonce] = (server_nonce, expires_at_ms)
        return True, "ok", {
            "clientNonce": client_nonce,
            "serverNonce": server_nonce,
            "timestampMs": timestamp_ms,
            "expiresAtMs": expires_at_ms,
        }

    def consume(self, client_nonce: str, server_nonce: str) -> Tuple[bool, str]:
        if not isinstance(client_nonce, str) or not isinstance(server_nonce, str):
            return False, "Missing nonce headers."
        now = self._clock_ms()
        with self._lock:
            self._prune_locked(now)
            if client_nonce in self._used:
                return False, "Replay detected (nonce already used)."
            entry = self._pending.pop(client_nonce, None)
            if entry is None:
                return False, "Unknown or expired challenge nonce."
            expected_server_nonce, expires_at_ms = entry
            if now > expires_at_ms:
                return False, "Challenge expired."
            if not hmac.compare_digest(expected_server_nonce, server_nonce):
                return False, "Server nonce mismatch."
            self._used[client_nonce] = now + MAX_CLOCK_SKEW_MS + CHALLENGE_TTL_MS
            return True, "ok"


class JobBudget:
    def __init__(
        self,
        max_requests: int,
        rate_limit_ms: int,
        expires_at_ms: int,
        deadline_mono: float,
        cancel_event: threading.Event,
        clock_ms=now_ms,
        sleep_fn=time.sleep,
    ) -> None:
        self._lock = threading.Lock()
        self.max_requests = max(1, min(HARD_MAX_REQUESTS, int(max_requests)))
        self.rate_limit_ms = max(MIN_RATE_LIMIT_MS, min(MAX_RATE_LIMIT_MS, int(rate_limit_ms)))
        self.expires_at_ms = int(expires_at_ms)
        self.deadline_mono = float(deadline_mono)
        self.cancel_event = cancel_event
        self._clock_ms = clock_ms
        self._sleep_fn = sleep_fn
        self.requests_used = 0
        self._last_req_ms = -1

    def reserve(self) -> Tuple[bool, str]:
        while True:
            if self.cancel_event.is_set():
                return False, "Job cancelled."
            if time.monotonic() >= self.deadline_mono:
                return False, "Job timed out."
            now = self._clock_ms()
            if now > self.expires_at_ms:
                return False, "Job expired before request."
            with self._lock:
                if self.requests_used >= self.max_requests:
                    return False, f"Job request budget reached ({self.max_requests})."
                if self._last_req_ms >= 0:
                    earliest = self._last_req_ms + self.rate_limit_ms
                    if now < earliest:
                        wait_s = min((earliest - now) / 1000.0, max(0.0, self.deadline_mono - time.monotonic()))
                    else:
                        wait_s = 0.0
                else:
                    wait_s = 0.0
                if wait_s <= 0.0:
                    self._last_req_ms = now
                    self.requests_used += 1
                    return True, "ok"
            if wait_s > 0.0:
                if self.cancel_event.wait(timeout=min(wait_s, 0.25)):
                    return False, "Job cancelled."


def _parse_raw_http_headers(raw_bytes: bytes) -> Tuple[int, Dict[str, List[str]]]:
    text = raw_bytes.decode("iso-8859-1", errors="replace").replace("\r\n", "\n")
    lines = text.split("\n")
    if not lines:
        raise OSError("Empty HTTP response")
    m = re.match(r"^HTTP/\d(?:\.\d)?\s+(\d{3})\b", lines[0].strip())
    if not m:
        raise OSError("Invalid HTTP status line")
    status = int(m.group(1))
    headers: Dict[str, List[str]] = {}
    for line in lines[1:]:
        if not line.strip():
            break
        if ":" not in line:
            continue
        k, v = line.split(":", 1)
        headers.setdefault(k.strip().lower(), []).append(v.strip())
    return status, headers


def _parse_set_cookie_flags(raw_values: List[str]) -> List[Dict[str, Any]]:
    out: List[Dict[str, Any]] = []
    for raw in raw_values:
        parts = [p.strip() for p in raw.split(";") if p.strip()]
        if not parts:
            continue
        name = parts[0].split("=", 1)[0].strip() or "<unnamed>"
        name = re.sub(r"[^A-Za-z0-9._\-<>]", "", name)[:64]
        attrs = [p.lower() for p in parts[1:]]
        out.append(
            {
                "name": name,
                "secure": any(a == "secure" for a in attrs),
                "httpOnly": any(a == "httponly" for a in attrs),
                "sameSite": any(a == "samesite" or a.startswith("samesite=") for a in attrs),
            }
        )
    return out


def _match_cert_pattern(pattern: str, host: str) -> bool:
    pat = pattern.strip().lower().rstrip(".")
    hst = host.strip().lower().rstrip(".")
    if not pat or not hst:
        return False
    if pat == hst:
        return True
    if pat.startswith("*."):
        suffix = pat[1:]
        return hst.endswith(suffix) and hst.count(".") == pat.count(".")
    return False


class TargetNetworkClient:
    """IP-pinned HTTP/HTTPS/TLS client so DNS rebinding cannot bypass scope checks."""

    def __init__(self, scope_gate: BridgeScopeGate, budget: JobBudget, user_agent: str, bridge_token: str) -> None:
        self.scope_gate = scope_gate
        self.budget = budget
        self.user_agent = user_agent
        self.bridge_token = bridge_token

    def http_request(
        self,
        method: str,
        url: str,
        require_https: bool = True,
        follow_redirects: bool = False,
        max_redirects: int = MAX_REDIRECTS,
        max_body_bytes: int = 0,
        extra_headers: Optional[Dict[str, str]] = None,
    ) -> Dict[str, Any]:
        method = method.upper()
        if method not in ALLOWED_HTTP_METHODS:
            return {"ok": False, "error": f"Method '{method}' is not allowed."}
        cur_url = url
        cur_headers: Dict[str, str] = {"User-Agent": self.user_agent, "Connection": "close"}
        if extra_headers:
            for k, v in extra_headers.items():
                if k.lower() in ("origin",) and v == EVIL_ORIGIN:
                    cur_headers[k] = v
        prev_host: Optional[str] = None
        collected_cookies: List[Dict[str, Any]] = []
        hops = max(0, min(MAX_REDIRECTS, max_redirects)) if follow_redirects else 0

        for hop in range(hops + 1):
            ok, reason, info = self.scope_gate.check_url(
                cur_url,
                require_https=require_https,
                allow_redirect_only=(hop > 0),
            )
            if not ok or info is None:
                return {"ok": False, "error": redact(reason, self.bridge_token, 200)}
            host = info["host"]
            port = info["port"]
            scheme = info["scheme"]
            path = info["path"]
            explicit_priv = info["explicitPrivateIp"]
            if prev_host is not None and prev_host != host:
                cur_headers = {
                    k: v for k, v in cur_headers.items() if k.lower() not in CROSS_HOST_SENSITIVE_HEADERS
                }
            prev_host = host

            dns_ok, dns_reason, ips = self.scope_gate.resolve_and_validate(host, port, explicit_priv)
            if not dns_ok:
                return {"ok": False, "error": redact(dns_reason, self.bridge_token, 200)}
            pinned_ip = ips[0]

            reserved, res_reason = self.budget.reserve()
            if not reserved:
                return {"ok": False, "error": redact(res_reason, self.bridge_token, 200)}

            rem = max(0.5, min(SOCKET_TIMEOUT_SECONDS, self.budget.deadline_mono - time.monotonic()))
            try:
                status, raw_headers, body_bytes = self._send_pinned(
                    method=method,
                    scheme=scheme,
                    host=host,
                    pinned_ip=pinned_ip,
                    port=port,
                    path=path,
                    headers=cur_headers,
                    timeout=rem,
                    max_body_bytes=max_body_bytes,
                )
            except (OSError, ssl.SSLError, http.client.HTTPException) as exc:
                return {"ok": False, "error": redact(f"{exc.__class__.__name__}: {exc}", self.bridge_token, 200)}

            set_cookies = raw_headers.get("set-cookie", [])
            if set_cookies:
                for meta in _parse_set_cookie_flags(set_cookies):
                    if meta not in collected_cookies:
                        collected_cookies.append(meta)
            safe_headers = {k: v for k, v in raw_headers.items() if k != "set-cookie"}

            if not follow_redirects or status not in REDIRECT_STATUSES:
                return {
                    "ok": True,
                    "finalUrl": safe_url_for_log(cur_url, self.bridge_token),
                    "statusCode": status,
                    "headers": safe_headers,
                    "cookies": collected_cookies,
                    "body": body_bytes.decode("utf-8", errors="replace"),
                }

            locations = safe_headers.get("location", [])
            location = locations[0].strip() if locations else ""
            if not location:
                return {"ok": False, "error": f"HTTP {status} redirect missing Location header."}
            if hop >= hops:
                return {"ok": False, "error": f"Exceeded maximum of {hops} redirects."}
            next_url = urljoin(cur_url, location)
            cur_url = next_url

        return {"ok": False, "error": "No response received."}

    def _send_pinned(
        self,
        method: str,
        scheme: str,
        host: str,
        pinned_ip: str,
        port: int,
        path: str,
        headers: Dict[str, str],
        timeout: float,
        max_body_bytes: int,
    ) -> Tuple[int, Dict[str, List[str]], bytes]:
        sock = socket.create_connection((pinned_ip, port), timeout=timeout)
        sock.settimeout(timeout)
        conn_sock: socket.socket = sock
        try:
            if scheme == "https":
                ctx = ssl.create_default_context()
                ctx.check_hostname = True
                ctx.verify_mode = ssl.CERT_REQUIRED
                conn_sock = ctx.wrap_socket(sock, server_hostname=host)
                conn_sock.settimeout(timeout)
            safe_path = path.replace("\r", "").replace("\n", "") or "/"
            if not safe_path.startswith("/"):
                safe_path = "/" + safe_path
            default_port = 443 if scheme == "https" else 80
            host_header = f"[{host}]" if ":" in host else host
            if port != default_port:
                host_header = f"{host_header}:{port}"
            req_lines = [
                f"{method} {safe_path} HTTP/1.1",
                f"Host: {host_header}",
                f"User-Agent: {headers.get('User-Agent', self.user_agent).replace(chr(13), '').replace(chr(10), '')}",
                "Connection: close",
            ]
            for k, v in headers.items():
                if k.lower() in ("host", "user-agent", "connection"):
                    continue
                req_lines.append(f"{k}: {v.replace(chr(13), '').replace(chr(10), '')}")
            raw_req = ("\r\n".join(req_lines) + "\r\n\r\n").encode("ascii", errors="replace")
            conn_sock.sendall(raw_req)

            buf = bytearray()
            header_end = -1
            while len(buf) < MAX_RAW_HEADER_BYTES + max(0, max_body_bytes):
                chunk = conn_sock.recv(2048)
                if not chunk:
                    break
                buf.extend(chunk)
                idx = buf.find(b"\r\n\r\n")
                if idx >= 0:
                    header_end = idx
                    break
                idx2 = buf.find(b"\n\n")
                if idx2 >= 0:
                    header_end = idx2
                    break
                if len(buf) >= MAX_RAW_HEADER_BYTES:
                    break
            if header_end < 0:
                raise OSError("Response headers exceeded size limit or were incomplete")
            sep_len = 4 if buf[header_end : header_end + 4] == b"\r\n\r\n" else 2
            header_bytes = bytes(buf[:header_end])
            status, parsed_headers = _parse_raw_http_headers(header_bytes)
            body = b""
            if max_body_bytes > 0 and method != "HEAD":
                body_buf = bytearray(buf[header_end + sep_len :])
                while len(body_buf) < max_body_bytes:
                    chunk = conn_sock.recv(min(2048, max_body_bytes - len(body_buf)))
                    if not chunk:
                        break
                    body_buf.extend(chunk)
                body = bytes(body_buf[:max_body_bytes])
            return status, parsed_headers, body
        finally:
            try:
                conn_sock.close()
            except OSError:
                pass

    def inspect_tls(self, host: str, port: int = 443) -> Dict[str, Any]:
        ok, reason, info = self.scope_gate.check_host(host, scheme="https", port=port, require_https=True)
        if not ok or info is None:
            return {"ok": False, "error": redact(reason, self.bridge_token, 200)}
        dns_ok, dns_reason, ips = self.scope_gate.resolve_and_validate(info["host"], port, info["explicitPrivateIp"])
        if not dns_ok:
            return {"ok": False, "error": redact(dns_reason, self.bridge_token, 200)}
        pinned_ip = ips[0]
        reserved, res_reason = self.budget.reserve()
        if not reserved:
            return {"ok": False, "error": redact(res_reason, self.bridge_token, 200)}
        rem = max(0.5, min(SOCKET_TIMEOUT_SECONDS, self.budget.deadline_mono - time.monotonic()))
        ctx = ssl.create_default_context()
        ctx.check_hostname = True
        ctx.verify_mode = ssl.CERT_REQUIRED
        raw_sock: Optional[socket.socket] = None
        tls_sock: Optional[ssl.SSLSocket] = None
        try:
            raw_sock = socket.create_connection((pinned_ip, port), timeout=rem)
            raw_sock.settimeout(rem)
            tls_sock = ctx.wrap_socket(raw_sock, server_hostname=info["host"])
            proto = tls_sock.version() or "unknown"
            cipher_info = tls_sock.cipher()
            cipher = cipher_info[0] if cipher_info else "unknown"
            cert = tls_sock.getpeercert() or {}
            sans = [
                str(val) for key, val in cert.get("subjectAltName", ()) if key == "DNS"
            ]
            cn = None
            for rdn in cert.get("subject", ()):
                for k, v in rdn:
                    if k == "commonName":
                        cn = str(v)
                        break
            not_after = cert.get("notAfter")
            days_left: Optional[int] = None
            if not_after:
                dt = datetime.datetime.strptime(not_after, "%b %d %H:%M:%S %Y %Z").replace(
                    tzinfo=datetime.timezone.utc
                )
                delta = dt - datetime.datetime.now(datetime.timezone.utc)
                days_left = int(delta.total_seconds() // 86400)
            hostname_match = (
                any(_match_cert_pattern(s, info["host"]) for s in sans)
                if sans
                else bool(cn and _match_cert_pattern(cn, info["host"]))
            )
            return {
                "ok": True,
                "protocol": proto,
                "cipher": cipher,
                "sans": sans,
                "cn": cn,
                "daysLeft": days_left,
                "hostnameMatch": hostname_match,
            }
        except ssl.SSLCertVerificationError as exc:
            return {"ok": True, "verificationError": redact(str(exc), self.bridge_token, 160)}
        except (OSError, ssl.SSLError, ValueError) as exc:
            return {"ok": False, "error": redact(f"{exc.__class__.__name__}: {exc}", self.bridge_token, 160)}
        finally:
            for s in (tls_sock, raw_sock):
                if s is not None:
                    try:
                        s.close()
                    except OSError:
                        pass


def validate_job_payload(payload: Any, clock_ms=now_ms) -> Tuple[bool, str, Optional[Dict[str, Any]]]:
    if not isinstance(payload, dict):
        return False, "Job payload must be a JSON object.", None
    extra = set(payload.keys()) - ALLOWED_JOB_FIELDS
    if extra:
        return False, f"Unknown job field(s) rejected: {', '.join(sorted(extra)[:5])}.", None

    job_id = payload.get("jobId")
    if not isinstance(job_id, str) or not _JOB_ID_RE.match(job_id):
        return False, "Invalid or missing jobId.", None
    job_type = payload.get("jobType")
    if not isinstance(job_type, str) or job_type not in ALLOWED_JOB_TYPES:
        return False, "Job type is not in the allowlist.", None
    target = payload.get("target")
    if not isinstance(target, str) or not target.strip() or len(target) > 300:
        return False, "Invalid or missing target.", None
    if contains_dangerous_chars(target.strip()):
        return False, "Target contains blocked characters.", None

    http_method = payload.get("httpMethod", "GET")
    if not isinstance(http_method, str) or http_method.upper() not in ALLOWED_HTTP_METHODS:
        return False, "Only GET or HEAD httpMethod is allowed.", None
    http_method = http_method.upper()

    check_name = payload.get("checkName", "")
    if job_type == "scope_audit_check":
        if not isinstance(check_name, str) or check_name not in ALLOWED_SCOPE_AUDIT_CHECKS:
            return False, "scope_audit_check checkName is not in the fixed allowlist.", None
    elif check_name not in ("", None):
        return False, "checkName is only valid for scope_audit_check.", None

    raw_scope = payload.get("scopeSnapshot")
    if not isinstance(raw_scope, list) or not raw_scope or len(raw_scope) > 100:
        return False, "scopeSnapshot must be a non-empty list.", None
    scope_entries: List[Tuple[str, bool]] = []
    for item in raw_scope:
        if not isinstance(item, dict):
            return False, "Each scopeSnapshot entry must be an object.", None
        bad_keys = set(item.keys()) - ALLOWED_SCOPE_ENTRY_FIELDS
        if bad_keys:
            return False, "Unknown field in scopeSnapshot entry.", None
        pat = item.get("pattern")
        inc = item.get("includeApex", True)
        if not isinstance(pat, str) or not isinstance(inc, bool):
            return False, "Invalid scopeSnapshot entry types.", None
        norm = normalize_pattern(pat)
        if not norm or is_overly_broad_wildcard(norm):
            return False, f"Invalid or overly broad scope pattern '{pat[:40]}'.", None
        scope_entries.append((norm, inc))

    raw_excl = payload.get("exclusions", [])
    if not isinstance(raw_excl, list) or len(raw_excl) > 100 or not all(isinstance(x, str) for x in raw_excl):
        return False, "exclusions must be a list of strings.", None
    raw_redir = payload.get("redirectApprovedHosts", [])
    if not isinstance(raw_redir, list) or len(raw_redir) > 50 or not all(isinstance(x, str) for x in raw_redir):
        return False, "redirectApprovedHosts must be a list of strings.", None
    raw_ports = payload.get("allowedPorts", [80, 443])
    if (
        not isinstance(raw_ports, list)
        or not raw_ports
        or len(raw_ports) > 10
        or not all(isinstance(p, int) and not isinstance(p, bool) and 1 <= p <= 65535 for p in raw_ports)
    ):
        return False, "allowedPorts must be a list of valid port integers.", None
    allow_priv = payload.get("allowListedPrivateTargets", False)
    if not isinstance(allow_priv, bool):
        return False, "allowListedPrivateTargets must be a boolean.", None

    user_agent = payload.get("userAgent", "OLENTU-ScopeAudit/1.0")
    if not isinstance(user_agent, str) or not user_agent.strip() or len(user_agent) > 140:
        return False, "Invalid userAgent.", None
    user_agent = re.sub(r"[\r\n\x00-\x1F\x7F]", "", user_agent).strip()
    if not user_agent.startswith("OLENTU-ScopeAudit/"):
        return False, "userAgent must start with OLENTU-ScopeAudit/.", None

    rate_limit_ms = payload.get("rateLimitMs", 1000)
    if not isinstance(rate_limit_ms, int) or isinstance(rate_limit_ms, bool):
        return False, "rateLimitMs must be an integer.", None
    rate_limit_ms = max(MIN_RATE_LIMIT_MS, min(MAX_RATE_LIMIT_MS, rate_limit_ms))

    max_requests = payload.get("maxRequests", 10)
    if not isinstance(max_requests, int) or isinstance(max_requests, bool) or max_requests < 1:
        return False, "maxRequests must be a positive integer.", None
    max_requests = min(HARD_MAX_REQUESTS, max_requests)

    expires_at_ms = payload.get("expiresAtMs")
    if not isinstance(expires_at_ms, int) or isinstance(expires_at_ms, bool):
        return False, "expiresAtMs must be an integer.", None
    if clock_ms() > expires_at_ms:
        return False, "Job has already expired.", None

    return True, "ok", {
        "jobId": job_id,
        "jobType": job_type,
        "target": target.strip(),
        "httpMethod": http_method,
        "checkName": check_name or "",
        "scopeEntries": scope_entries,
        "exclusions": list(raw_excl),
        "redirectApprovedHosts": list(raw_redir),
        "allowedPorts": list(raw_ports),
        "allowListedPrivateTargets": allow_priv,
        "userAgent": user_agent,
        "rateLimitMs": rate_limit_ms,
        "maxRequests": max_requests,
        "expiresAtMs": expires_at_ms,
    }


def _first_header(headers: Dict[str, List[str]], name: str) -> str:
    vals = headers.get(name.lower(), [])
    return vals[0].strip() if vals else ""


def execute_validated_job(
    job: Dict[str, Any],
    bridge_token: str,
    cancel_event: threading.Event,
    clock_ms=now_ms,
    resolver=None,
) -> Dict[str, Any]:
    started_ms = clock_ms()
    deadline_mono = time.monotonic() + min(
        MAX_JOB_SECONDS,
        max(0.5, (job["expiresAtMs"] - started_ms) / 1000.0),
    )
    gate = BridgeScopeGate(
        scope_entries=job["scopeEntries"],
        exclusions=job["exclusions"],
        redirect_approved_hosts=job["redirectApprovedHosts"],
        allowed_ports=job["allowedPorts"],
        allow_listed_private=job["allowListedPrivateTargets"],
        resolver=resolver,
    )
    budget = JobBudget(
        max_requests=job["maxRequests"],
        rate_limit_ms=job["rateLimitMs"],
        expires_at_ms=job["expiresAtMs"],
        deadline_mono=deadline_mono,
        cancel_event=cancel_event,
        clock_ms=clock_ms,
    )
    net = TargetNetworkClient(gate, budget, job["userAgent"], bridge_token)

    def finish(status: str, evidence: str, error: str = "") -> Dict[str, Any]:
        duration = max(0, clock_ms() - started_ms)
        return {
            "jobId": job["jobId"],
            "status": status,
            "evidence": redact(evidence, bridge_token, MAX_EVIDENCE_CHARS),
            "error": redact(error, bridge_token, 240),
            "durationMs": duration,
            "requestsUsed": budget.requests_used,
        }

    job_type = job["jobType"]
    target = job["target"]

    if job_type == "dns_lookup":
        ok, reason, info = gate.check_url(target, require_https=False)
        if not ok or info is None:
            return finish("INCONCLUSIVE", "", reason)
        dns_ok, dns_reason, ips = gate.resolve_and_validate(info["host"], info["port"], info["explicitPrivateIp"])
        if not dns_ok:
            return finish("INCONCLUSIVE", "", dns_reason)
        return finish("BASELINE", f"DNS {info['host']} resolved {len(ips)} address(es): {', '.join(ips[:6])}")

    if job_type == "tls_certificate":
        return _run_tls_check(job, gate, net, finish)

    if job_type == "http_headers":
        ok, reason, info = gate.check_url(target, require_https=True)
        if not ok or info is None:
            return finish("INCONCLUSIVE", "", reason)
        url = f"https://{info['host']}{':' + str(info['port']) if info['port'] != 443 else ''}{info['path']}"
        res = net.http_request(
            method=job["httpMethod"],
            url=url,
            require_https=True,
            follow_redirects=False,
            max_body_bytes=0,
        )
        if not res["ok"]:
            return finish("INCONCLUSIVE", "", res["error"])
        header_names = sorted(k for k in res["headers"].keys() if k != "set-cookie")
        preview_keys = ", ".join(header_names[:20]) or "none"
        return finish(
            "BASELINE",
            f"{job['httpMethod']} HTTP {res['statusCode']} | Header names ({len(header_names)}): {preview_keys}",
        )

    if job_type == "scope_audit_check":
        check_name = job["checkName"]
        if check_name == "tls_certificate":
            return _run_tls_check(job, gate, net, finish)
        if check_name == "https_redirect":
            ok, reason, info = gate.check_url(target, require_https=False)
            if not ok or info is None:
                return finish("INCONCLUSIVE", "", reason)
            res = net.http_request("GET", f"http://{info['host']}/", require_https=False, follow_redirects=False, max_body_bytes=0)
            if not res["ok"]:
                return finish("INCONCLUSIVE", "", res["error"])
            st = res["statusCode"]
            loc = _first_header(res["headers"], "location")
            safe_loc = safe_url_for_log(loc, bridge_token) if loc else ""
            if st in REDIRECT_STATUSES:
                if loc.lower().startswith("https://"):
                    dest_url = urljoin(f"http://{info['host']}/", loc)
                    dok, dreason, dinfo = gate.check_url(dest_url, require_https=True, allow_redirect_only=True)
                    if not dok or dinfo is None:
                        return finish("INCONCLUSIVE", f"HTTP {st} redirects to blocked target ({safe_loc}): {dreason}")
                    if dinfo["host"] != info["host"]:
                        return finish("INCONCLUSIVE", f"HTTP {st} redirects to a different host ({safe_loc}); not followed.")
                    return finish("SAFE", f"HTTP {st} redirects to HTTPS ({safe_loc}).")
                return finish("SUSPICIOUS", f"HTTP {st} redirects to non-HTTPS Location ({safe_loc or 'empty'}).")
            if 200 <= st <= 299:
                return finish("SUSPICIOUS", f"HTTP {st} served over plain HTTP without redirecting to HTTPS (headers only).")
            return finish("INCONCLUSIVE", f"HTTP {st} returned over plain HTTP without redirect.")

        ok, reason, info = gate.check_url(target, require_https=True)
        if not ok or info is None:
            return finish("INCONCLUSIVE", "", reason)
        host = info["host"]
        port = info["port"]
        base_url = f"https://{host}{':' + str(port) if port != 443 else ''}"

        if check_name == "security_headers":
            res = net.http_request("GET", f"{base_url}/", require_https=True, follow_redirects=True, max_body_bytes=0)
            if not res["ok"]:
                return finish("INCONCLUSIVE", "", res["error"])
            h = res["headers"]
            csp = _first_header(h, "content-security-policy").lower()
            checks = [
                ("Strict-Transport-Security", "strict-transport-security" in h),
                ("X-Content-Type-Options", "x-content-type-options" in h),
                ("X-Frame-Options/frame-ancestors", "x-frame-options" in h or "frame-ancestors" in csp),
                ("Referrer-Policy", "referrer-policy" in h),
                ("Content-Security-Policy", "content-security-policy" in h),
            ]
            present = [n for n, v in checks if v]
            missing = [n for n, v in checks if not v]
            key_missing = sum(
                1 for n in ("Strict-Transport-Security", "X-Frame-Options/frame-ancestors", "Content-Security-Policy")
                if n in missing
            )
            status = "BASELINE" if not missing else ("SUSPICIOUS" if key_missing >= 2 else "INCONCLUSIVE")
            return finish(
                status,
                f"HTTP {res['statusCode']} | Present: {', '.join(present) or 'none'} | Missing: {', '.join(missing) or 'none'}",
            )

        if check_name == "cookie_flags":
            res = net.http_request("GET", f"{base_url}/", require_https=True, follow_redirects=True, max_body_bytes=0)
            if not res["ok"]:
                return finish("INCONCLUSIVE", "", res["error"])
            cookies = res["cookies"]
            if not cookies:
                return finish("BASELINE", "No Set-Cookie headers returned on HTTPS response (baseline — no cookies set).")
            parts = []
            suspicious = False
            for c in cookies:
                flags = []
                notes = []
                if c["secure"]:
                    flags.append("Secure")
                else:
                    suspicious = True
                    notes.append("missing Secure")
                is_sess = any(t in c["name"].lower() for t in SESSION_COOKIE_TERMS)
                if c["httpOnly"]:
                    flags.append("HttpOnly")
                elif is_sess:
                    suspicious = True
                    notes.append("missing HttpOnly on session/auth cookie")
                else:
                    notes.append("non-session cookie, HttpOnly not required")
                if c["sameSite"]:
                    flags.append("SameSite")
                note_s = f" ({'; '.join(notes)})" if notes else ""
                parts.append(f"{c['name']}[{','.join(flags) or 'none'}]{note_s}")
            return finish("SUSPICIOUS" if suspicious else "BASELINE", f"Cookies ({len(cookies)}): {'; '.join(parts)}")

        if check_name == "server_disclosure":
            res = net.http_request("GET", f"{base_url}/", require_https=True, follow_redirects=True, max_body_bytes=0)
            if not res["ok"]:
                return finish("INCONCLUSIVE", "", res["error"])
            server = _first_header(res["headers"], "server")[:80]
            powered = _first_header(res["headers"], "x-powered-by")[:80]
            has_ver = bool((server and _VERSION_RE.search(server)) or (powered and _VERSION_RE.search(powered)))
            return finish(
                "SUSPICIOUS" if has_ver else "BASELINE",
                f"Server={server or 'absent'} | X-Powered-By={powered or 'absent'}",
            )

        if check_name == "security_txt":
            res = net.http_request("GET", f"{base_url}/.well-known/security.txt", require_https=True, follow_redirects=False, max_body_bytes=0)
            if not res["ok"]:
                return finish("INCONCLUSIVE", "", res["error"])
            st = res["statusCode"]
            if st == 200:
                return finish("BASELINE", "/.well-known/security.txt: present (HTTP 200)")
            if st in REDIRECT_STATUSES:
                return finish("BASELINE", f"/.well-known/security.txt: redirected (HTTP {st}, not followed)")
            return finish("BASELINE", f"/.well-known/security.txt: absent (HTTP {st})")

        if check_name == "cors_policy":
            res = net.http_request(
                "GET",
                f"{base_url}/",
                require_https=True,
                follow_redirects=False,
                max_body_bytes=0,
                extra_headers={"Origin": EVIL_ORIGIN},
            )
            if not res["ok"]:
                return finish("INCONCLUSIVE", "", res["error"])
            acao = _first_header(res["headers"], "access-control-allow-origin")
            acac = _first_header(res["headers"], "access-control-allow-credentials")
            if acao.lower() == EVIL_ORIGIN and acac.lower() == "true":
                return finish("SUSPICIOUS", f"HTTP {res['statusCode']} | ACAO={acao} | ACAC={acac} | Origin reflection with credentials enabled.")
            return finish("BASELINE", f"HTTP {res['statusCode']} | ACAO={acao or 'none'} | ACAC={acac or 'none'}")

        if check_name == "exposed_files":
            parts = []
            suspicious = False
            success = 0
            last_err = ""
            for p in EXPOSED_PATHS:
                res = net.http_request("GET", f"{base_url}{p}", require_https=True, follow_redirects=False, max_body_bytes=0)
                if not res["ok"]:
                    last_err = res["error"]
                    parts.append(f"{p}: stopped ({res['error']})")
                    if "budget" in res["error"].lower() or "cancel" in res["error"].lower() or "expir" in res["error"].lower():
                        break
                    continue
                success += 1
                st = res["statusCode"]
                ct = _first_header(res["headers"], "content-type").split(";", 1)[0].strip().lower()
                if st in REDIRECT_STATUSES:
                    parts.append(f"{p}: {st} (redirected)")
                elif st == 200:
                    parts.append(f"{p}: 200 ({ct or 'unknown'})")
                    if ct != "text/html":
                        suspicious = True
                else:
                    parts.append(f"{p}: {st}")
            if success == 0:
                return finish("INCONCLUSIVE", "", f"All exposed_files probes failed ({last_err or 'error'}).")
            return finish("SUSPICIOUS" if suspicious else "BASELINE", ", ".join(parts))

    return finish("INCONCLUSIVE", "", "Unsupported job configuration.")


def _run_tls_check(job: Dict[str, Any], gate: BridgeScopeGate, net: TargetNetworkClient, finish) -> Dict[str, Any]:
    ok, reason, info = gate.check_url(job["target"], require_https=True)
    if not ok or info is None:
        return finish("INCONCLUSIVE", "", reason)
    res = net.inspect_tls(info["host"], port=info["port"])
    if not res["ok"]:
        return finish("INCONCLUSIVE", "", res["error"])
    if "verificationError" in res:
        return finish("SUSPICIOUS", f"Certificate verification failed: {res['verificationError']}")
    days = res["daysLeft"]
    if days is None:
        return finish("INCONCLUSIVE", f"TLS={res['protocol']} | Certificate expiry field missing.")
    proto_ok = res["protocol"] in ("TLSv1.2", "TLSv1.3")
    host_ok = bool(res["hostnameMatch"])
    sans = res["sans"]
    san_preview = (",".join(sans[:5]) + (f"+{len(sans) - 5}" if len(sans) > 5 else "")) if sans else (res["cn"] or "none")
    warn = "EXPIRED" if days < 0 else ("WARNING<=7d" if days <= 7 else ("WARNING<=14d" if days <= 14 else ("NOTICE<=30d" if days <= 30 else "ok")))
    status = "SUSPICIOUS" if (not proto_ok or not host_ok or days < MIN_CERT_EXPIRY_DAYS) else ("BASELINE" if days <= 30 else "SAFE")
    return finish(status, f"TLS={res['protocol']} | cipher={res['cipher']} | SANs=[{san_preview}] | expires_in={days}d ({warn}) | hostname_match={host_ok}")


class OlentuBridgeServer(ThreadingHTTPServer):
    allow_reuse_address = True

    def __init__(
        self,
        port: int,
        token: str,
        bridge_dir: str,
        clock_ms=now_ms,
        resolver=None,
    ) -> None:
        if len(token) < MIN_TOKEN_LENGTH:
            raise ValueError(f"Bridge token must be at least {MIN_TOKEN_LENGTH} characters.")
        self.bind_port = int(port)
        self.bridge_token = token
        self.token_bytes = token.encode("utf-8")
        self.bridge_dir = os.path.realpath(bridge_dir)
        self.clock_ms = clock_ms
        self.resolver = resolver
        self.challenges = BridgeChallengeStore(clock_ms=clock_ms)
        self.concurrency_sem = threading.BoundedSemaphore(MAX_CONCURRENCY)
        self._jobs_lock = threading.Lock()
        self._active_jobs: Dict[str, threading.Event] = {}
        super().__init__((BIND_HOST, self.bind_port), OlentuBridgeHandler)
        self.bind_port = self.server_address[1]

    def register_job(self, job_id: str) -> threading.Event:
        ev = threading.Event()
        with self._jobs_lock:
            self._active_jobs[job_id] = ev
        return ev

    def unregister_job(self, job_id: str) -> None:
        with self._jobs_lock:
            self._active_jobs.pop(job_id, None)

    def cancel_job(self, job_id: str) -> bool:
        with self._jobs_lock:
            ev = self._active_jobs.get(job_id)
            if ev is not None:
                ev.set()
                return True
            return False

    def allowed_hosts(self) -> Set[str]:
        return {BIND_HOST, f"{BIND_HOST}:{self.bind_port}"}


class OlentuBridgeHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server: OlentuBridgeServer

    def setup(self) -> None:
        super().setup()
        self.request.settimeout(SOCKET_TIMEOUT_SECONDS)

    def log_message(self, format: str, *args: Any) -> None:
        # Deliberately suppress default logging to prevent leaking tokens, nonces, or targets.
        return

    def _send_json(
        self,
        code: int,
        payload: Dict[str, Any],
        sign_ctx: Optional[Tuple[str, str, str]] = None,
    ) -> None:
        raw = json.dumps(payload, separators=(",", ":"), sort_keys=True).encode("utf-8")
        if len(raw) > MAX_OUTPUT_BYTES:
            raw = json.dumps({"error": "Bridge output exceeded size limit."}, separators=(",", ":")).encode("utf-8")
            code = 500
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(raw)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("Connection", "close")
        if sign_ctx is not None:
            c_nonce, s_nonce, path = sign_ctx
            sig = hmac_hex(self.server.token_bytes, response_sig_message(c_nonce, s_nonce, path, raw))
            self.send_header("X-Olentu-Response-Signature", sig)
        self.end_headers()
        try:
            self.wfile.write(raw)
            self.wfile.flush()
            self.close_connection = True
            self.connection.shutdown(socket.SHUT_WR)
        except OSError:
            pass

    def _check_loopback_headers(self) -> Optional[str]:
        # Reject ALL browser requests carrying an Origin header.
        if self.headers.get("Origin") is not None:
            return "Browser Origin header rejected."
        host = (self.headers.get("Host") or "").strip().lower()
        if host not in self.server.allowed_hosts():
            return "Unexpected Host header rejected."
        return None

    def _read_bounded_json(self) -> Tuple[Optional[bytes], Optional[Any], Optional[str]]:
        ctype = (self.headers.get("Content-Type") or "").split(";", 1)[0].strip().lower()
        if ctype != "application/json":
            return None, None, "Content-Type must be application/json."
        cl_raw = self.headers.get("Content-Length")
        if cl_raw is None or not cl_raw.isdigit():
            return None, None, "Valid Content-Length required."
        length = int(cl_raw)
        if length < 0 or length > MAX_REQUEST_BYTES:
            return None, None, "Request body exceeds maximum size."
        body = self.rfile.read(length)
        if len(body) != length:
            return None, None, "Incomplete request body."
        try:
            parsed = json.loads(body.decode("utf-8"))
        except (UnicodeDecodeError, json.JSONDecodeError):
            return None, None, "Invalid JSON body."
        return body, parsed, None

    def _verify_signed_request(self, path: str, body_bytes: bytes) -> Tuple[bool, str, Optional[Tuple[str, str, str]]]:
        c_nonce = (self.headers.get("X-Olentu-Client-Nonce") or "").strip()
        s_nonce = (self.headers.get("X-Olentu-Server-Nonce") or "").strip()
        sig = (self.headers.get("X-Olentu-Signature") or "").strip().lower()
        if not c_nonce or not s_nonce or not _NONCE_HEX_RE.match(sig):
            return False, "Missing or malformed authentication headers.", None
        ok, reason = self.server.challenges.consume(c_nonce, s_nonce)
        if not ok:
            return False, reason, None
        expected = hmac_hex(self.server.token_bytes, request_sig_message(c_nonce, s_nonce, path, body_bytes))
        if not hmac.compare_digest(expected, sig):
            return False, "HMAC signature verification failed.", None
        return True, "ok", (c_nonce, s_nonce, path)

    def do_GET(self) -> None:
        err = self._check_loopback_headers()
        if err:
            self._send_json(403, {"error": err})
            return
        self._send_json(405, {"error": "Method not allowed. Use authenticated POST endpoints."})

    def do_POST(self) -> None:
        err = self._check_loopback_headers()
        if err:
            self._send_json(403, {"error": err})
            return
        path = urlparse(self.path).path
        if path not in ("/v1/challenge", "/v1/health", "/v1/job", "/v1/cancel"):
            self._send_json(404, {"error": "Unknown endpoint."})
            return
        body_bytes, payload, read_err = self._read_bounded_json()
        if read_err or body_bytes is None:
            self._send_json(400, {"error": read_err or "Invalid request."})
            return

        if path == "/v1/challenge":
            if not isinstance(payload, dict) or set(payload.keys()) - ALLOWED_CHALLENGE_FIELDS:
                self._send_json(400, {"error": "Invalid challenge fields."})
                return
            ok, msg, data = self.server.challenges.issue(
                payload.get("clientNonce", ""), payload.get("timestampMs")
            )
            if not ok or data is None:
                self._send_json(401, {"error": msg})
                return
            proof = hmac_hex(
                self.server.token_bytes,
                challenge_proof_message(
                    data["clientNonce"], data["serverNonce"], data["timestampMs"], data["expiresAtMs"]
                ),
            )
            self._send_json(
                200,
                {
                    "serverNonce": data["serverNonce"],
                    "expiresAtMs": data["expiresAtMs"],
                    "serverProof": proof,
                    "version": BRIDGE_VERSION,
                },
            )
            return

        # All other endpoints require a fresh single-use HMAC challenge-response.
        auth_ok, auth_err, sign_ctx = self._verify_signed_request(path, body_bytes)
        if not auth_ok or sign_ctx is None:
            self._send_json(401, {"error": auth_err})
            return

        if path == "/v1/health":
            if not isinstance(payload, dict) or set(payload.keys()) - ALLOWED_HEALTH_FIELDS:
                self._send_json(400, {"error": "Invalid health fields."}, sign_ctx=sign_ctx)
                return
            self._send_json(
                200,
                {
                    "ok": True,
                    "version": BRIDGE_VERSION,
                    "allowedJobs": sorted(ALLOWED_JOB_TYPES),
                    "allowedChecks": sorted(ALLOWED_SCOPE_AUDIT_CHECKS),
                    "serverTimeMs": self.server.clock_ms(),
                },
                sign_ctx=sign_ctx,
            )
            return

        if path == "/v1/cancel":
            if not isinstance(payload, dict) or set(payload.keys()) - ALLOWED_CANCEL_FIELDS:
                self._send_json(400, {"error": "Invalid cancel fields."}, sign_ctx=sign_ctx)
                return
            job_id = payload.get("jobId")
            if not isinstance(job_id, str) or not _JOB_ID_RE.match(job_id):
                self._send_json(400, {"error": "Invalid jobId."}, sign_ctx=sign_ctx)
                return
            cancelled = self.server.cancel_job(job_id)
            self._send_json(200, {"ok": True, "jobId": job_id, "cancelled": cancelled}, sign_ctx=sign_ctx)
            return

        # /v1/job
        if not self.server.concurrency_sem.acquire(blocking=False):
            self._send_json(429, {"error": "Bridge concurrency limit reached."}, sign_ctx=sign_ctx)
            return
        try:
            valid, verr, job = validate_job_payload(payload, clock_ms=self.server.clock_ms)
            if not valid or job is None:
                self._send_json(400, {"error": verr}, sign_ctx=sign_ctx)
                return
            cancel_ev = self.server.register_job(job["jobId"])
            try:
                result = execute_validated_job(
                    job=job,
                    bridge_token=self.server.bridge_token,
                    cancel_event=cancel_ev,
                    clock_ms=self.server.clock_ms,
                    resolver=self.server.resolver,
                )
            finally:
                self.server.unregister_job(job["jobId"])
            self._send_json(200, result, sign_ctx=sign_ctx)
        finally:
            self.server.concurrency_sem.release()


def _ensure_inside_dir(path: str, base_dir: str) -> str:
    real_base = os.path.realpath(base_dir)
    real_target = os.path.realpath(path)
    if real_target != real_base and not real_target.startswith(real_base + os.sep):
        raise ValueError("Path must remain inside the bridge directory.")
    return real_target


def load_token_file(token_path: str, bridge_dir: str, enforce_perms: bool = True) -> str:
    safe_path = _ensure_inside_dir(token_path, bridge_dir)
    if os.path.islink(token_path):
        raise ValueError("Token file must not be a symbolic link.")
    st = os.stat(safe_path)
    if not stat.S_ISREG(st.st_mode):
        raise ValueError("Token file must be a regular file.")
    if enforce_perms and os.name == "posix":
        mode = stat.S_IMODE(st.st_mode)
        if mode & 0o077 != 0:
            raise ValueError("Token file permissions are too open; run: chmod 600 <token-file>")
    with open(safe_path, "r", encoding="utf-8") as fh:
        token = fh.read().strip()
    if len(token) < MIN_TOKEN_LENGTH:
        raise ValueError(f"Bridge token must be at least {MIN_TOKEN_LENGTH} characters.")
    if any(ch in token for ch in ("\r", "\n")):
        raise ValueError("Bridge token must be a single line.")
    return token


def write_pid_file(pid_path: str, bridge_dir: str) -> None:
    safe_path = _ensure_inside_dir(pid_path, bridge_dir)
    fd = os.open(safe_path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w", encoding="utf-8") as fh:
        fh.write(f"{os.getpid()}\n")


def main(argv: Optional[List[str]] = None) -> int:
    bridge_dir = os.path.dirname(os.path.realpath(__file__))
    parser = argparse.ArgumentParser(description="OLENTU loopback-only Linux Bridge")
    parser.add_argument("--host", default=BIND_HOST, help="Must be 127.0.0.1")
    parser.add_argument("--port", type=int, default=DEFAULT_PORT, help="Loopback TCP port (1024-65535)")
    parser.add_argument("--token-file", default=os.path.join(bridge_dir, ".token"), help="Token file inside bridge/")
    parser.add_argument("--write-pid", action="store_true", help="Write PID to bridge/.olentu_bridge.pid")
    args = parser.parse_args(argv)

    if args.host != BIND_HOST:
        sys.stderr.write("Refusing to bind outside 127.0.0.1.\n")
        return 2
    if not (1024 <= args.port <= 65535):
        sys.stderr.write("Port must be between 1024 and 65535.\n")
        return 2

    try:
        token = load_token_file(args.token_file, bridge_dir, enforce_perms=True)
    except (OSError, ValueError) as exc:
        sys.stderr.write(f"Token error: {exc}\n")
        return 2

    server = OlentuBridgeServer(args.port, token, bridge_dir)
    pid_path = os.path.join(bridge_dir, ".olentu_bridge.pid")
    if args.write_pid:
        write_pid_file(pid_path, bridge_dir)

    def _stop(_sig, _frame):
        threading.Thread(target=server.shutdown, daemon=True).start()

    signal.signal(signal.SIGTERM, _stop)
    signal.signal(signal.SIGINT, _stop)

    sys.stdout.write(f"OLENTU Bridge v{BRIDGE_VERSION} listening on http://{BIND_HOST}:{server.bind_port}\n")
    sys.stdout.flush()
    try:
        server.serve_forever()
    finally:
        server.server_close()
        if args.write_pid and os.path.exists(pid_path):
            try:
                os.remove(pid_path)
            except OSError:
                pass
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
