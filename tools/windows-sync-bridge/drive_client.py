"""Google OAuth 2.0 (Desktop loopback + PKCE) and Drive v3 appDataFolder client.

Stores all tokens and sync snapshots outside the git repository under
``%LOCALAPPDATA%\\TachiMeowmi\\sync-bridge\\``. Uses only the Python 3.12 stdlib.
"""

from __future__ import annotations

import base64
from dataclasses import dataclass
import hashlib
import html
from http.server import BaseHTTPRequestHandler, HTTPServer
import json
import os
from pathlib import Path
import secrets
import threading
import time
from typing import Any, Callable
import urllib.error
import urllib.parse
import urllib.request
import webbrowser

from sync_merger import (
    SYNC_FILENAME,
    SyncEnvelopeV1,
    decode_gzip_json,
    encode_gzip_json,
    envelopes_content_equal,
)

DRIVE_APPDATA_SCOPE = "https://www.googleapis.com/auth/drive.appdata"
GOOGLE_AUTH_URL = "https://accounts.google.com/o/oauth2/v2/auth"
GOOGLE_TOKEN_URL = "https://oauth2.googleapis.com/token"
DRIVE_API_BASE = "https://www.googleapis.com/drive/v3"
DRIVE_UPLOAD_BASE = "https://www.googleapis.com/upload/drive/v3"


class DriveError(RuntimeError):
    """Base error for Google Drive sync failures."""


class DriveAuthError(DriveError):
    """Raised when Google OAuth login or token refresh fails."""


class ETagConflictError(DriveError):
    """Raised when Drive returns HTTP 412 Precondition Failed."""


class DriveNotFoundError(DriveError):
    """Raised when a Drive file no longer exists (HTTP 404)."""


@dataclass
class HttpResponse:
    status: int
    headers: dict[str, str]
    body: bytes

    def header(self, name: str, default: str = "") -> str:
        target = name.lower()
        for key, value in self.headers.items():
            if key.lower() == target:
                return value
        return default


HttpTransport = Callable[[str, str, dict[str, str], bytes | None, int], HttpResponse]


def _extract_google_error_detail(resp: HttpResponse) -> str:
    """Extract an actionable error message from a Google API JSON error body."""
    if not resp.body:
        return ""
    try:
        data = json.loads(resp.body.decode("utf-8", errors="replace"))
    except Exception:
        return ""
    if not isinstance(data, dict):
        return ""
    err = data.get("error")
    if isinstance(err, dict):
        message = str(err.get("message") or "").strip()
        if message:
            return message
        errors_list = err.get("errors")
        if isinstance(errors_list, list):
            for item in errors_list:
                if isinstance(item, dict):
                    item_msg = str(item.get("message") or "").strip()
                    if item_msg:
                        return item_msg
                    reason = str(item.get("reason") or "").strip()
                    if reason:
                        return reason
        status = str(err.get("status") or "").strip()
        if status:
            return status
    elif isinstance(err, str) and err.strip():
        return err.strip()
    return ""


def _drive_http_error_message(fallback: str, resp: HttpResponse) -> str:
    detail = _extract_google_error_detail(resp)
    if detail:
        return f"{detail} (HTTP {resp.status})"
    return f"{fallback} (HTTP {resp.status})."


def default_http_transport(
    method: str,
    url: str,
    headers: dict[str, str],
    body: bytes | None,
    timeout: int = 30,
) -> HttpResponse:
    req = urllib.request.Request(url=url, data=body, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return HttpResponse(
                status=resp.status,
                headers=dict(resp.headers.items()),
                body=resp.read(),
            )
    except urllib.error.HTTPError as exc:
        err_body = exc.read() if exc.fp is not None else b""
        return HttpResponse(
            status=exc.code,
            headers=dict(exc.headers.items()) if exc.headers else {},
            body=err_body,
        )
    except urllib.error.URLError as exc:
        raise DriveError(f"Network error contacting Google API: {exc.reason}") from exc


def get_state_dir() -> Path:
    """Return the per-user state directory outside the git repo."""
    local_app_data = os.environ.get("LOCALAPPDATA")
    if local_app_data:
        return Path(local_app_data) / "TachiMeowmi" / "sync-bridge"
    return Path.home() / ".local" / "share" / "tachimeowmi" / "sync-bridge"


def atomic_write_json(path: Path, data: dict[str, Any]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp_path = path.with_suffix(path.suffix + ".tmp")
    tmp_path.write_text(json.dumps(data, indent=2, sort_keys=True), encoding="utf-8")
    os.replace(tmp_path, path)


def read_json_file(path: Path) -> dict[str, Any] | None:
    if not path.is_file():
        return None
    raw = json.loads(path.read_text(encoding="utf-8"))
    if not isinstance(raw, dict):
        return None
    return raw


def load_snapshot(path: Path | None = None) -> dict[str, Any] | None:
    target = path or (get_state_dir() / "sync_snapshot.json")
    return read_json_file(target)


def save_snapshot(snapshot: dict[str, Any], path: Path | None = None) -> None:
    target = path or (get_state_dir() / "sync_snapshot.json")
    atomic_write_json(target, snapshot)


def build_pkce_pair() -> tuple[str, str]:
    verifier = secrets.token_urlsafe(64)
    digest = hashlib.sha256(verifier.encode("ascii")).digest()
    challenge = base64.urlsafe_b64encode(digest).rstrip(b"=").decode("ascii")
    return verifier, challenge


@dataclass
class SyncUploadResult:
    envelope: SyncEnvelopeV1
    file_id: str
    etag: str
    created: bool
    skipped: bool
    retries: int


def _multipart_related(
    metadata: dict[str, Any],
    payload_bytes: bytes,
    content_type: str,
) -> tuple[bytes, str]:
    boundary = f"tachimeowmi_{secrets.token_hex(12)}"
    meta_json = json.dumps(metadata, ensure_ascii=False).encode("utf-8")
    parts = [
        f"--{boundary}\r\n".encode("ascii"),
        b"Content-Type: application/json; charset=UTF-8\r\n\r\n",
        meta_json,
        b"\r\n",
        f"--{boundary}\r\n".encode("ascii"),
        f"Content-Type: {content_type}\r\n\r\n".encode("ascii"),
        payload_bytes,
        b"\r\n",
        f"--{boundary}--\r\n".encode("ascii"),
    ]
    return b"".join(parts), f"multipart/related; boundary={boundary}"


class GoogleDriveClient:
    """Google OAuth 2.0 + Drive v3 REST client scoped to appDataFolder."""

    def __init__(
        self,
        client_id: str,
        client_secret: str = "",
        *,
        state_dir: Path | None = None,
        transport: HttpTransport | None = None,
        clock: Callable[[], float] | None = None,
    ) -> None:
        self.client_id = client_id.strip()
        self.client_secret = client_secret.strip()
        self.state_dir = state_dir or get_state_dir()
        self.tokens_path = self.state_dir / "tokens.json"
        self.transport = transport or default_http_transport
        self._clock = clock or time.time
        self._tokens: dict[str, Any] | None = None

    def load_tokens(self) -> dict[str, Any] | None:
        if self._tokens is None:
            self._tokens = read_json_file(self.tokens_path)
        return self._tokens

    def save_tokens(self, tokens: dict[str, Any]) -> None:
        self._tokens = dict(tokens)
        atomic_write_json(self.tokens_path, self._tokens)

    def clear_tokens(self) -> None:
        self._tokens = None
        if self.tokens_path.is_file():
            self.tokens_path.unlink()

    def login_interactive(self, timeout_seconds: int = 180, open_browser: bool = True) -> dict[str, str]:
        """Run Google Desktop OAuth 2.0 loopback login with PKCE (S256)."""
        if not self.client_id or self.client_id.startswith("YOUR_"):
            raise DriveAuthError(
                "googleClientId is not configured. Copy config.example.json to "
                f"{self.state_dir / 'config.json'} and add your Desktop OAuth Client ID."
            )

        verifier, challenge = build_pkce_pair()
        expected_state = secrets.token_urlsafe(24)
        callback_result: dict[str, str | None] = {"code": None, "state": None, "error": None}
        done_event = threading.Event()

        class _CallbackHandler(BaseHTTPRequestHandler):
            def do_GET(self) -> None:  # noqa: N802
                parsed = urllib.parse.urlparse(self.path)
                params = urllib.parse.parse_qs(parsed.query)
                callback_result["code"] = (params.get("code") or [None])[0]
                callback_result["state"] = (params.get("state") or [None])[0]
                callback_result["error"] = (params.get("error") or [None])[0]

                if callback_result["error"]:
                    msg = f"Sign-in failed: {html.escape(callback_result['error'])}. You may close this tab."
                    status = 400
                else:
                    msg = "TachiMeowmi Google Drive sign-in complete. You may close this tab."
                    status = 200

                body = (
                    "<!doctype html><html><head><meta charset='utf-8'>"
                    "<title>TachiMeowmi Sync Bridge</title></head>"
                    "<body style='font-family:Segoe UI,sans-serif;padding:32px;'>"
                    f"<h2>TachiMeowmi Sync Bridge</h2><p>{msg}</p></body></html>"
                ).encode("utf-8")
                self.send_response(status)
                self.send_header("Content-Type", "text/html; charset=utf-8")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)
                done_event.set()

            def log_message(self, format: str, *args: Any) -> None:  # noqa: A002
                return

        server = HTTPServer(("127.0.0.1", 0), _CallbackHandler)
        port = server.server_address[1]
        redirect_uri = f"http://127.0.0.1:{port}"

        auth_params = {
            "client_id": self.client_id,
            "redirect_uri": redirect_uri,
            "response_type": "code",
            "scope": DRIVE_APPDATA_SCOPE,
            "access_type": "offline",
            "prompt": "consent",
            "code_challenge": challenge,
            "code_challenge_method": "S256",
            "state": expected_state,
        }
        auth_url = f"{GOOGLE_AUTH_URL}?{urllib.parse.urlencode(auth_params)}"

        server_thread = threading.Thread(target=server.serve_forever, daemon=True)
        server_thread.start()
        try:
            if open_browser:
                webbrowser.open(auth_url)
            print(f"Open this URL if your browser did not launch automatically:\n{auth_url}")
            finished = done_event.wait(timeout=timeout_seconds)
        finally:
            server.shutdown()
            server.server_close()

        if not finished:
            raise DriveAuthError("Timed out waiting for Google sign-in callback.")
        if callback_result["error"]:
            raise DriveAuthError(f"Google sign-in returned error: {callback_result['error']}")
        if callback_result["state"] != expected_state:
            raise DriveAuthError("OAuth state mismatch during sign-in. Please retry.")
        code = callback_result["code"]
        if not code:
            raise DriveAuthError("Google sign-in did not return an authorization code.")

        token_payload = {
            "client_id": self.client_id,
            "code": code,
            "code_verifier": verifier,
            "grant_type": "authorization_code",
            "redirect_uri": redirect_uri,
        }
        if self.client_secret:
            token_payload["client_secret"] = self.client_secret

        resp = self.transport(
            "POST",
            GOOGLE_TOKEN_URL,
            {"Content-Type": "application/x-www-form-urlencoded"},
            urllib.parse.urlencode(token_payload).encode("utf-8"),
            30,
        )
        data = self._parse_json(resp, "OAuth token exchange")
        if resp.status != 200 or "access_token" not in data:
            raise DriveAuthError(
                f"Token exchange failed ({resp.status}): {data.get('error_description') or data.get('error') or 'unknown'}"
            )

        tokens: dict[str, Any] = {
            "access_token": data["access_token"],
            "refresh_token": data.get("refresh_token", ""),
            "expires_at": int(self._clock()) + int(data.get("expires_in", 3600)),
            "scope": data.get("scope", DRIVE_APPDATA_SCOPE),
            "token_type": data.get("token_type", "Bearer"),
        }
        self.save_tokens(tokens)

        profile = self.fetch_user_profile()
        tokens["email"] = profile.get("emailAddress", "")
        tokens["display_name"] = profile.get("displayName", "")
        self.save_tokens(tokens)
        return profile

    def refresh_access_token(self) -> str:
        tokens = self.load_tokens()
        if not tokens or not tokens.get("refresh_token"):
            raise DriveAuthError("No Google refresh token found. Run the login command first.")

        payload = {
            "client_id": self.client_id,
            "grant_type": "refresh_token",
            "refresh_token": tokens["refresh_token"],
        }
        if self.client_secret:
            payload["client_secret"] = self.client_secret

        resp = self.transport(
            "POST",
            GOOGLE_TOKEN_URL,
            {"Content-Type": "application/x-www-form-urlencoded"},
            urllib.parse.urlencode(payload).encode("utf-8"),
            30,
        )
        data = self._parse_json(resp, "OAuth token refresh")
        if resp.status != 200 or "access_token" not in data:
            err = data.get("error", "")
            if err == "invalid_grant":
                raise DriveAuthError(
                    "Google session expired or was revoked. Run the login command again."
                )
            raise DriveAuthError(
                f"Token refresh failed ({resp.status}): {data.get('error_description') or err or 'unknown'}"
            )

        tokens["access_token"] = data["access_token"]
        tokens["expires_at"] = int(self._clock()) + int(data.get("expires_in", 3600))
        if data.get("refresh_token"):
            tokens["refresh_token"] = data["refresh_token"]
        self.save_tokens(tokens)
        return str(tokens["access_token"])

    def get_access_token(self) -> str:
        tokens = self.load_tokens()
        if not tokens:
            raise DriveAuthError("Not signed in to Google Drive. Run the login command first.")
        expires_at = int(tokens.get("expires_at", 0))
        access_token = str(tokens.get("access_token", ""))
        if not access_token or int(self._clock()) >= expires_at - 60:
            return self.refresh_access_token()
        return access_token

    def _auth_headers(self, extra: dict[str, str] | None = None) -> dict[str, str]:
        headers = {"Authorization": f"Bearer {self.get_access_token()}"}
        if extra:
            headers.update(extra)
        return headers

    def _parse_json(self, resp: HttpResponse, label: str) -> dict[str, Any]:
        if not resp.body:
            return {}
        try:
            data = json.loads(resp.body.decode("utf-8"))
            return data if isinstance(data, dict) else {}
        except Exception as exc:
            raise DriveError(f"Invalid JSON from Google during {label} (HTTP {resp.status}).") from exc

    def fetch_user_profile(self) -> dict[str, str]:
        url = f"{DRIVE_API_BASE}/about?fields=user(emailAddress,displayName)"
        resp = self.transport("GET", url, self._auth_headers(), None, 30)
        if resp.status == 401:
            self.refresh_access_token()
            resp = self.transport("GET", url, self._auth_headers(), None, 30)
        if resp.status != 200:
            raise DriveError(_drive_http_error_message("Failed to fetch Google profile", resp))
        data = self._parse_json(resp, "fetch_user_profile")
        user = data.get("user")
        if not isinstance(user, dict):
            return {"emailAddress": "", "displayName": ""}
        return {
            "emailAddress": str(user.get("emailAddress", "")),
            "displayName": str(user.get("displayName", "")),
        }

    def find_app_data_file(self, filename: str = SYNC_FILENAME) -> dict[str, Any] | None:
        safe_name = filename.replace("\\", "\\\\").replace("'", "\\'")
        query = urllib.parse.urlencode(
            {
                "spaces": "appDataFolder",
                "q": f"name = '{safe_name}' and trashed = false",
                "fields": "files(id,name,modifiedTime,size)",
                "orderBy": "modifiedTime desc",
                "pageSize": "10",
            }
        )
        url = f"{DRIVE_API_BASE}/files?{query}"
        resp = self.transport("GET", url, self._auth_headers(), None, 30)
        if resp.status == 401:
            self.refresh_access_token()
            resp = self.transport("GET", url, self._auth_headers(), None, 30)
        if resp.status != 200:
            raise DriveError(_drive_http_error_message("Failed to search Drive appDataFolder", resp))
        data = self._parse_json(resp, "find_app_data_file")
        files = data.get("files")
        if isinstance(files, list) and files:
            first = files[0]
            if isinstance(first, dict) and first.get("id"):
                return first
        return None

    def download_with_etag(self, file_id: str) -> tuple[bytes, str]:
        url = f"{DRIVE_API_BASE}/files/{urllib.parse.quote(file_id)}?alt=media"
        resp = self.transport("GET", url, self._auth_headers(), None, 60)
        if resp.status == 401:
            self.refresh_access_token()
            resp = self.transport("GET", url, self._auth_headers(), None, 60)
        if resp.status == 404:
            raise DriveNotFoundError(_drive_http_error_message(f"Sync file {file_id} not found on Drive", resp))
        if resp.status != 200:
            raise DriveError(_drive_http_error_message(f"Failed to download sync file {file_id}", resp))
        etag = resp.header("ETag")
        return resp.body, etag

    def create_app_data_file(
        self,
        filename: str,
        payload_bytes: bytes,
        content_type: str = "application/gzip",
    ) -> tuple[str, str]:
        metadata = {"name": filename, "parents": ["appDataFolder"]}
        body, multipart_type = _multipart_related(metadata, payload_bytes, content_type)
        url = f"{DRIVE_UPLOAD_BASE}/files?uploadType=multipart&fields=id,name,modifiedTime,size"
        headers = self._auth_headers({"Content-Type": multipart_type})
        resp = self.transport("POST", url, headers, body, 60)
        if resp.status == 401:
            self.refresh_access_token()
            resp = self.transport("POST", url, self._auth_headers({"Content-Type": multipart_type}), body, 60)
        if resp.status not in {200, 201}:
            raise DriveError(
                _drive_http_error_message(f"Failed to create {filename} in Drive appDataFolder", resp)
            )
        data = self._parse_json(resp, "create_app_data_file")
        file_id = str(data.get("id", ""))
        if not file_id:
            raise DriveError("Drive create response did not include a file ID.")
        return file_id, resp.header("ETag")

    def update_app_data_file_if_match(
        self,
        file_id: str,
        payload_bytes: bytes,
        etag: str,
        content_type: str = "application/gzip",
    ) -> str:
        url = f"{DRIVE_UPLOAD_BASE}/files/{urllib.parse.quote(file_id)}?uploadType=media&fields=id,name,modifiedTime,size"
        extra: dict[str, str] = {"Content-Type": content_type}
        if etag:
            extra["If-Match"] = etag
        resp = self.transport("PATCH", url, self._auth_headers(extra), payload_bytes, 60)
        if resp.status == 401:
            self.refresh_access_token()
            resp = self.transport("PATCH", url, self._auth_headers(extra), payload_bytes, 60)
        if resp.status == 404:
            raise DriveNotFoundError(
                _drive_http_error_message(f"Drive sync file {file_id} no longer exists", resp)
            )
        if resp.status == 412:
            detail = _extract_google_error_detail(resp)
            if detail:
                raise ETagConflictError(f"{detail} (HTTP {resp.status})")
            raise ETagConflictError(
                "Drive file changed on another device during upload (HTTP 412 Precondition Failed)."
            )
        if resp.status != 200:
            raise DriveError(_drive_http_error_message("Failed to update Drive sync file", resp))
        return resp.header("ETag")

    def sync_with_etag_retry(
        self,
        merge_fn: Callable[[SyncEnvelopeV1 | None], SyncEnvelopeV1],
        *,
        filename: str = SYNC_FILENAME,
        max_retries: int = 3,
        skip_if_unchanged: bool = True,
    ) -> SyncUploadResult:
        """Download, merge, and upload with If-Match optimistic concurrency retries."""
        for attempt in range(max_retries + 1):
            existing = self.find_app_data_file(filename)
            if existing is None:
                merged = merge_fn(None)
                payload = encode_gzip_json(merged)
                file_id, etag = self.create_app_data_file(filename, payload)
                return SyncUploadResult(
                    envelope=merged,
                    file_id=file_id,
                    etag=etag,
                    created=True,
                    skipped=False,
                    retries=attempt,
                )

            file_id = str(existing["id"])
            try:
                raw_bytes, etag = self.download_with_etag(file_id)
            except DriveNotFoundError:
                if attempt >= max_retries:
                    raise
                continue

            remote_env = decode_gzip_json(raw_bytes)
            merged = merge_fn(remote_env)
            if skip_if_unchanged and envelopes_content_equal(remote_env, merged):
                return SyncUploadResult(
                    envelope=merged,
                    file_id=file_id,
                    etag=etag,
                    created=False,
                    skipped=True,
                    retries=attempt,
                )
            payload = encode_gzip_json(merged)
            try:
                new_etag = self.update_app_data_file_if_match(file_id, payload, etag)
                return SyncUploadResult(
                    envelope=merged,
                    file_id=file_id,
                    etag=new_etag,
                    created=False,
                    skipped=False,
                    retries=attempt,
                )
            except (ETagConflictError, DriveNotFoundError):
                if attempt >= max_retries:
                    raise
        raise ETagConflictError("Exceeded maximum ETag retry attempts.")
