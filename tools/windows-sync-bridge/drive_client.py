"""Google OAuth 2.0 (Desktop loopback + PKCE) and Drive v3 appDataFolder client.

Stores all tokens and sync snapshots outside the git repository under
``%LOCALAPPDATA%\\TachiMeowmi\\sync-bridge\\``. Uses only the Python 3.12 stdlib.
"""

from __future__ import annotations

import base64
import ctypes
from dataclasses import dataclass
import gzip
import hashlib
import html
from http.server import BaseHTTPRequestHandler, HTTPServer
import json
import math
import os
from pathlib import Path
import platform
import re
import secrets
import socket
import threading
import time
from typing import Any, Callable
import urllib.error
import urllib.parse
import urllib.request
import uuid
import webbrowser

from sync_merger import (
    DEVICE_SYNC_PREFIX,
    SYNC_FILENAME,
    SyncEnvelopeV1,
    UnsupportedSchemaVersionError,
    decode_gzip_json,
    device_sync_filename,
    encode_gzip_json,
    envelopes_content_equal,
    is_sync_envelope_filename,
    reduce_envelopes,
)

DRIVE_APPDATA_SCOPE = "https://www.googleapis.com/auth/drive.appdata"
DRIVE_FILE_SCOPE = "https://www.googleapis.com/auth/drive.file"
DRIVE_LIBRARY_ROOT_NAME = "TachiMeowmi Library"
FOLDER_MIME_TYPE = "application/vnd.google-apps.folder"
CBZ_MIME_TYPE = "application/vnd.comicbook+zip"
GOOGLE_AUTH_URL = "https://accounts.google.com/o/oauth2/v2/auth"
GOOGLE_TOKEN_URL = "https://oauth2.googleapis.com/token"
DRIVE_API_BASE = "https://www.googleapis.com/drive/v3"
DRIVE_UPLOAD_BASE = "https://www.googleapis.com/upload/drive/v3"

DEVICE_IDENTITY_FILENAME = "device_identity.json"
ACCOUNT_FILE_MAP_FILENAME = "account_file_map.json"
SYNC_LOCK_FILENAME = "sync.lock"


class DriveError(RuntimeError):
    """Base error for Google Drive sync failures."""


class DriveAuthError(DriveError):
    """Raised when Google OAuth login or token refresh fails."""


class ETagConflictError(DriveError):
    """Raised when Drive returns HTTP 412 Precondition Failed."""


class DriveNotFoundError(DriveError):
    """Raised when a Drive file no longer exists (HTTP 404)."""


class DriveTrashDeniedError(DriveError):
    """Raised when explicit Drive file trashing fails safety revalidation."""


class IncompatibleRemoteSyncError(DriveError):
    """Raised when any remote sync file is unreadable or has schemaVersion > supported."""


class SyncLockError(DriveError):
    """Raised when another live sync writer holds sync.lock for the state directory."""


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


def _default_machine_id() -> str:
    parts = [platform.node(), platform.machine(), str(uuid.getnode())]
    if os.name == "nt":
        try:
            import winreg

            with winreg.OpenKey(
                winreg.HKEY_LOCAL_MACHINE,
                r"SOFTWARE\Microsoft\Cryptography",
            ) as key:
                guid, _ = winreg.QueryValueEx(key, "MachineGuid")
                if guid:
                    parts.append(str(guid))
        except Exception:
            pass
    return "|".join(parts)


def compute_clone_fingerprint(state_dir: Path, *, machine_id: str | None = None) -> str:
    """Compute a deterministic fingerprint binding state_dir path and host machine."""
    resolved_machine = machine_id if machine_id is not None else _default_machine_id()
    norm_path = os.path.normcase(str(state_dir.resolve()))
    raw = f"{resolved_machine}|{norm_path}"
    return hashlib.sha256(raw.encode("utf-8")).hexdigest()


def _is_valid_uuid4(value: Any) -> bool:
    if not isinstance(value, str):
        return False
    cleaned = value.strip()
    if cleaned != cleaned.lower():
        return False
    try:
        parsed = uuid.UUID(cleaned)
    except ValueError:
        return False
    return parsed.version == 4 and str(parsed) == cleaned


def load_or_create_device_identity(
    state_dir: Path,
    *,
    machine_id: str | None = None,
    now_ms: int | None = None,
) -> dict[str, Any]:
    """Load opaque lowercase UUID v4 installId, auto-rotating if state_dir was cloned."""
    path = state_dir / DEVICE_IDENTITY_FILENAME
    current_fp = compute_clone_fingerprint(state_dir, machine_id=machine_id)
    existing = read_json_file(path)
    if (
        isinstance(existing, dict)
        and _is_valid_uuid4(existing.get("installId"))
        and str(existing.get("cloneFingerprint") or "") == current_fp
    ):
        return {
            "installId": str(existing["installId"]),
            "cloneFingerprint": current_fp,
            "createdAtMs": int(existing.get("createdAtMs") or 0),
            "rotated": False,
        }

    previous_id = str(existing.get("installId") or "") if isinstance(existing, dict) else ""
    new_install_id = str(uuid.uuid4()).lower()
    ts = int(time.time() * 1000) if now_ms is None else now_ms
    record: dict[str, Any] = {
        "installId": new_install_id,
        "cloneFingerprint": current_fp,
        "createdAtMs": ts,
    }
    if previous_id:
        record["rotatedFrom"] = previous_id
    atomic_write_json(path, record)
    record["rotated"] = bool(previous_id)
    return record


def load_account_file_map(state_dir: Path) -> dict[str, Any]:
    data = read_json_file(state_dir / ACCOUNT_FILE_MAP_FILENAME)
    return data if isinstance(data, dict) else {}


def save_account_file_map(state_dir: Path, file_map: dict[str, Any]) -> None:
    atomic_write_json(state_dir / ACCOUNT_FILE_MAP_FILENAME, file_map)


def normalize_account_email(email: str | None) -> str:
    return (email or "").strip().lower()


def _is_pid_alive(pid: int) -> bool:
    if pid <= 0:
        return False
    if os.name == "nt":
        PROCESS_QUERY_LIMITED_INFORMATION = 0x1000
        STILL_ACTIVE = 259
        kernel32 = ctypes.windll.kernel32
        handle = kernel32.OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, False, int(pid))
        if not handle:
            return False
        try:
            exit_code = ctypes.c_ulong(0)
            if kernel32.GetExitCodeProcess(handle, ctypes.byref(exit_code)) == 0:
                return False
            return exit_code.value == STILL_ACTIVE
        finally:
            kernel32.CloseHandle(handle)
    try:
        os.kill(pid, 0)
        return True
    except ProcessLookupError:
        return False
    except PermissionError:
        return True
    except OSError:
        return False


class StateDirLock:
    """Single-writer exclusive file lock (sync.lock) per state directory with stale-lock safety."""

    def __init__(
        self,
        state_dir: Path,
        *,
        stale_after_seconds: float = 1800.0,
        clock: Callable[[], float] | None = None,
    ) -> None:
        self.state_dir = state_dir
        self.lock_path = state_dir / SYNC_LOCK_FILENAME
        self.stale_after_seconds = float(stale_after_seconds)
        self._clock = clock or time.time
        self._token = secrets.token_hex(12)
        self._acquired = False

    def _try_create_lock(self) -> bool:
        self.state_dir.mkdir(parents=True, exist_ok=True)
        payload = json.dumps(
            {
                "pid": os.getpid(),
                "host": socket.gethostname(),
                "createdAt": self._clock(),
                "token": self._token,
            },
            sort_keys=True,
        ).encode("utf-8")
        try:
            fd = os.open(str(self.lock_path), os.O_CREAT | os.O_EXCL | os.O_WRONLY)
        except FileExistsError:
            return False
        try:
            os.write(fd, payload)
        finally:
            os.close(fd)
        self._acquired = True
        return True

    def _is_existing_lock_stale(self) -> bool:
        try:
            raw = self.lock_path.read_text(encoding="utf-8")
            info = json.loads(raw)
        except FileNotFoundError:
            return True
        except Exception:
            try:
                mtime = self.lock_path.stat().st_mtime
                return (self._clock() - mtime) >= self.stale_after_seconds
            except OSError:
                return True
        if not isinstance(info, dict):
            return True
        created_at = info.get("createdAt")
        if isinstance(created_at, (int, float)) and not isinstance(created_at, bool):
            if (self._clock() - float(created_at)) >= self.stale_after_seconds:
                return True
        lock_host = str(info.get("host") or "")
        lock_pid = info.get("pid")
        if lock_host == socket.gethostname() and isinstance(lock_pid, int) and not isinstance(lock_pid, bool):
            if not _is_pid_alive(lock_pid):
                return True
        return False

    def acquire(self) -> None:
        if self._try_create_lock():
            return
        if self._is_existing_lock_stale():
            try:
                self.lock_path.unlink()
            except FileNotFoundError:
                pass
            except OSError as exc:
                raise SyncLockError(f"Could not clear stale sync lock at {self.lock_path}: {exc}") from exc
            if self._try_create_lock():
                return
        raise SyncLockError(
            f"Another TachiMeowmi sync writer is already active (lock held at {self.lock_path})."
        )

    def release(self) -> None:
        if not self._acquired:
            return
        self._acquired = False
        try:
            existing = read_json_file(self.lock_path)
            if existing is None or existing.get("token") == self._token:
                self.lock_path.unlink()
        except FileNotFoundError:
            pass
        except OSError:
            pass

    def __enter__(self) -> StateDirLock:
        self.acquire()
        return self

    def __exit__(self, exc_type: Any, exc: Any, tb: Any) -> None:
        self.release()


@dataclass
class PerDeviceSyncResult:
    envelope: SyncEnvelopeV1
    remote_merged: SyncEnvelopeV1 | None
    file_id: str
    filename: str
    etag: str
    created: bool
    skipped: bool
    retries: int
    remote_files_count: int
    legacy_files: dict[str, dict[str, str]]
    old_writer_warning: str | None = None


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


def _escape_drive_query_value(value: str) -> str:
    return value.replace("\\", "\\\\").replace("'", "\\'")


def _sanitize_raw_drive_name(raw: str) -> str:
    cleaned = re.sub(r"[\x00-\x1f]", "", raw or "")
    cleaned = re.sub(r'[<>:"/\\|?*]', "_", cleaned)
    cleaned = re.sub(r"\s+", " ", cleaned)
    return cleaned.strip(" .")


def sanitize_drive_name(raw: str, max_len: int = 100) -> str:
    """Sanitize a manga folder or chapter filename for Google Drive and Windows."""
    cleaned = _sanitize_raw_drive_name(raw)
    if not cleaned:
        return "Untitled"
    truncated = cleaned[:max_len].strip(" .")
    return truncated or "Untitled"


def format_chapter_num_prop(chapter_number: float) -> str:
    """Format chapter number cleanly for Drive appProperties (e.g. '12.5' or '-1')."""
    try:
        num = float(chapter_number)
    except (TypeError, ValueError):
        return "-1"
    if not math.isfinite(num) or num < 0:
        return "-1"
    formatted = f"{num:.6f}".rstrip("0").rstrip(".")
    return formatted or "0"


def format_chapter_cbz_name(chapter_number: float, chapter_name: str) -> str:
    """Format a chapter backup filename per shared Drive Library naming spec."""
    try:
        num = float(chapter_number)
    except (TypeError, ValueError):
        num = -1.0

    if math.isfinite(num) and num >= 0:
        formatted = f"{num:.6f}".rstrip("0").rstrip(".") or "0"
        if "." in formatted:
            whole, frac = formatted.split(".", 1)
            num_str = f"{int(whole):03d}.{frac}"
        else:
            num_str = f"{int(formatted):03d}"
        prefix = f"Ch. {num_str}"
        sanitized_name = _sanitize_raw_drive_name(chapter_name)
        starts_with_ch = bool(
            re.match(r"^(?:chapter|ch)(?:[\s._:\-#0-9]|$)", sanitized_name, re.IGNORECASE)
        )
        base = f"{prefix} - {sanitized_name}" if (sanitized_name and not starts_with_ch) else prefix
        return f"{sanitize_drive_name(base, 115)}.cbz"

    return f"{sanitize_drive_name(chapter_name, 115)}.cbz"


def compute_chapter_hash(source_id: int, manga_url: str, chapter_url: str) -> str:
    """Compute canonical 32-char lowercase SHA-256 chapter hash."""
    raw = f"{int(source_id)}|{manga_url}|{chapter_url}"
    return hashlib.sha256(raw.encode("utf-8")).hexdigest()[:32]


def compute_manga_key_prop(source_id: int, manga_url: str) -> str:
    """Compute Drive appProperty manga key (raw if <= 90 UTF-8 bytes, else SHA-256[:32])."""
    raw = f"{int(source_id)}|{manga_url}"
    if len(raw.encode("utf-8")) <= 90:
        return raw
    return hashlib.sha256(raw.encode("utf-8")).hexdigest()[:32]


def build_chapter_app_properties(
    source_id: int,
    manga_url: str,
    chapter_url: str,
    chapter_number: float,
) -> dict[str, str]:
    """Build Google Drive appProperties metadata dict for a backed-up chapter .cbz."""
    return {
        "tachimeowmiRole": "chapter_cbz",
        "tachimeowmiMangaKey": compute_manga_key_prop(source_id, manga_url),
        "tachimeowmiChapterHash": compute_chapter_hash(source_id, manga_url, chapter_url),
        "tachimeowmiChapterNum": format_chapter_num_prop(chapter_number),
    }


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

    def has_drive_file_scope(self) -> bool:
        """Return True if saved OAuth tokens include Google Drive drive.file scope."""
        tokens = self.load_tokens()
        if not tokens:
            return False
        scope_str = str(tokens.get("scope") or "")
        return "drive.file" in scope_str

    def login_interactive(
        self,
        timeout_seconds: int = 180,
        open_browser: bool = True,
        include_drive_file: bool = True,
    ) -> dict[str, str]:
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

        requested_scope = f"{DRIVE_APPDATA_SCOPE} {DRIVE_FILE_SCOPE}" if include_drive_file else DRIVE_APPDATA_SCOPE
        auth_params = {
            "client_id": self.client_id,
            "redirect_uri": redirect_uri,
            "response_type": "code",
            "scope": requested_scope,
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
            "scope": data.get("scope", requested_scope),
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
        if data.get("scope"):
            tokens["scope"] = data["scope"]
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

    def _request_with_auth_retry(
        self,
        method: str,
        url: str,
        *,
        extra_headers: dict[str, str] | None = None,
        body: bytes | None = None,
        timeout: int = 30,
    ) -> HttpResponse:
        resp = self.transport(method, url, self._auth_headers(extra_headers), body, timeout)
        if resp.status == 401:
            self.refresh_access_token()
            resp = self.transport(method, url, self._auth_headers(extra_headers), body, timeout)
        return resp

    def find_or_create_folder(
        self,
        name: str,
        parent_id: str | None = None,
        app_properties: dict[str, str] | None = None,
    ) -> str:
        """Find or create a folder in Google Drive (spaces=drive)."""
        parent_clause = (
            f" and '{_escape_drive_query_value(parent_id)}' in parents" if parent_id else ""
        )

        # Match appProperties first when supplied.
        if app_properties:
            prop_clauses = " and ".join(
                f"appProperties has {{ key='{_escape_drive_query_value(k)}' and "
                f"value='{_escape_drive_query_value(v)}' }}"
                for k, v in app_properties.items()
            )
            q = f"{prop_clauses} and mimeType = '{FOLDER_MIME_TYPE}' and trashed = false{parent_clause}"
            query = urllib.parse.urlencode(
                {
                    "spaces": "drive",
                    "q": q,
                    "fields": "files(id,name,appProperties)",
                    "pageSize": "10",
                }
            )
            resp = self._request_with_auth_retry("GET", f"{DRIVE_API_BASE}/files?{query}")
            if resp.status != 200:
                raise DriveError(_drive_http_error_message("Failed to search Drive folders", resp))
            files = self._parse_json(resp, "find_or_create_folder(appProperties)").get("files")
            if isinstance(files, list) and files and isinstance(files[0], dict) and files[0].get("id"):
                return str(files[0]["id"])

        # Fallback to exact folder name under parent.
        safe_name = _escape_drive_query_value(name)
        q = f"name = '{safe_name}' and mimeType = '{FOLDER_MIME_TYPE}' and trashed = false{parent_clause}"
        query = urllib.parse.urlencode(
            {
                "spaces": "drive",
                "q": q,
                "fields": "files(id,name,appProperties)",
                "pageSize": "10",
            }
        )
        resp = self._request_with_auth_retry("GET", f"{DRIVE_API_BASE}/files?{query}")
        if resp.status != 200:
            raise DriveError(_drive_http_error_message("Failed to search Drive folders", resp))
        files = self._parse_json(resp, "find_or_create_folder(name)").get("files")
        if isinstance(files, list) and files and isinstance(files[0], dict) and files[0].get("id"):
            return str(files[0]["id"])

        # Create folder.
        metadata: dict[str, Any] = {
            "name": name,
            "mimeType": FOLDER_MIME_TYPE,
        }
        if parent_id:
            metadata["parents"] = [parent_id]
        if app_properties:
            metadata["appProperties"] = dict(app_properties)
        resp = self._request_with_auth_retry(
            "POST",
            f"{DRIVE_API_BASE}/files?fields=id,name",
            extra_headers={"Content-Type": "application/json; charset=UTF-8"},
            body=json.dumps(metadata, ensure_ascii=False).encode("utf-8"),
        )
        if resp.status not in {200, 201}:
            raise DriveError(_drive_http_error_message(f"Failed to create Drive folder '{name}'", resp))
        data = self._parse_json(resp, "create_folder")
        folder_id = str(data.get("id", ""))
        if not folder_id:
            raise DriveError(f"Drive create folder response for '{name}' did not include a file ID.")
        return folder_id

    def find_chapter_backup_by_hash(self, chapter_hash: str) -> dict[str, Any] | None:
        """Find an existing chapter .cbz backup on Drive by tachimeowmiChapterHash."""
        safe_hash = _escape_drive_query_value(chapter_hash)
        q = (
            f"appProperties has {{ key='tachimeowmiChapterHash' and value='{safe_hash}' }} "
            "and trashed = false"
        )
        query = urllib.parse.urlencode(
            {
                "spaces": "drive",
                "q": q,
                "fields": "files(id,name,size,parents,modifiedTime,appProperties)",
                "pageSize": "10",
            }
        )
        resp = self._request_with_auth_retry("GET", f"{DRIVE_API_BASE}/files?{query}")
        if resp.status != 200:
            raise DriveError(_drive_http_error_message("Failed to search Drive chapter backups", resp))
        files = self._parse_json(resp, "find_chapter_backup_by_hash").get("files")
        if isinstance(files, list):
            for item in files:
                if isinstance(item, dict) and item.get("id"):
                    return item
        return None

    def upload_cbz_resumable(
        self,
        parent_folder_id: str,
        file_name: str,
        cbz_bytes: bytes,
        app_properties: dict[str, str],
        existing_file_id: str | None = None,
    ) -> dict[str, Any]:
        """Upload or update a .cbz archive in Google Drive using uploadType=resumable."""
        fields = "id,name,size,parents,modifiedTime,appProperties"
        if existing_file_id:
            init_method = "PATCH"
            init_url = (
                f"{DRIVE_UPLOAD_BASE}/files/{urllib.parse.quote(existing_file_id)}"
                f"?uploadType=resumable&fields={fields}"
            )
            metadata: dict[str, Any] = {
                "name": file_name,
                "appProperties": dict(app_properties),
            }
        else:
            init_method = "POST"
            init_url = f"{DRIVE_UPLOAD_BASE}/files?uploadType=resumable&fields={fields}"
            metadata = {
                "name": file_name,
                "mimeType": CBZ_MIME_TYPE,
                "parents": [parent_folder_id],
                "appProperties": dict(app_properties),
            }

        init_headers = {
            "Content-Type": "application/json; charset=UTF-8",
            "X-Upload-Content-Type": CBZ_MIME_TYPE,
            "X-Upload-Content-Length": str(len(cbz_bytes)),
        }
        init_resp = self._request_with_auth_retry(
            init_method,
            init_url,
            extra_headers=init_headers,
            body=json.dumps(metadata, ensure_ascii=False).encode("utf-8"),
            timeout=60,
        )
        if init_resp.status not in {200, 201}:
            raise DriveError(
                _drive_http_error_message(f"Failed to initiate resumable upload for '{file_name}'", init_resp)
            )
        upload_url = init_resp.header("Location")
        if not upload_url:
            raise DriveError(
                f"Drive resumable upload initiation for '{file_name}' did not return a Location header."
            )

        put_resp = self._request_with_auth_retry(
            "PUT",
            upload_url,
            extra_headers={
                "Content-Type": CBZ_MIME_TYPE,
                "Content-Length": str(len(cbz_bytes)),
            },
            body=cbz_bytes,
            timeout=300,
        )
        if put_resp.status not in {200, 201}:
            raise DriveError(
                _drive_http_error_message(f"Failed to upload '{file_name}' to Google Drive", put_resp)
            )
        data = self._parse_json(put_resp, "upload_cbz_resumable")
        if not data.get("id"):
            raise DriveError(f"Drive upload response for '{file_name}' did not include a file ID.")
        return data

    def get_active_account_email(self, *, fetch_if_missing: bool = False) -> str:
        """Return normalized active Google account email from tokens (optionally fetching profile)."""
        tokens = self.load_tokens()
        if not tokens:
            return ""
        cached = normalize_account_email(str(tokens.get("email") or ""))
        if cached:
            return cached
        if not fetch_if_missing:
            return ""
        profile = self.fetch_user_profile()
        email = normalize_account_email(profile.get("emailAddress", ""))
        if email:
            tokens["email"] = profile.get("emailAddress", "")
            if profile.get("displayName"):
                tokens["display_name"] = profile.get("displayName", "")
            self.save_tokens(tokens)
        return email

    def list_app_data_sync_files(self) -> list[dict[str, Any]]:
        """Enumerate EVERY page and EVERY duplicate legacy/per-device sync file in appDataFolder."""
        q = f"(name = '{SYNC_FILENAME}' or name contains '{DEVICE_SYNC_PREFIX}') and trashed = false"
        all_files: list[dict[str, Any]] = []
        seen_ids: set[str] = set()
        page_token: str | None = None
        seen_tokens: set[str] = set()

        while True:
            params: dict[str, str] = {
                "spaces": "appDataFolder",
                "q": q,
                "fields": "nextPageToken,files(id,name,modifiedTime,size,md5Checksum)",
                "orderBy": "modifiedTime desc",
                "pageSize": "100",
            }
            if page_token:
                params["pageToken"] = page_token
            url = f"{DRIVE_API_BASE}/files?{urllib.parse.urlencode(params)}"
            resp = self._request_with_auth_retry("GET", url, timeout=30)
            if resp.status != 200:
                raise DriveError(_drive_http_error_message("Failed to list Drive appDataFolder sync files", resp))
            data = self._parse_json(resp, "list_app_data_sync_files")
            files = data.get("files")
            if isinstance(files, list):
                for item in files:
                    if not isinstance(item, dict):
                        continue
                    fid = str(item.get("id") or "")
                    if not fid or fid in seen_ids:
                        continue
                    name = str(item.get("name") or "")
                    if name and not is_sync_envelope_filename(name):
                        continue
                    normalized_item = dict(item)
                    if not name:
                        normalized_item["name"] = SYNC_FILENAME
                    seen_ids.add(fid)
                    all_files.append(normalized_item)

            next_token = data.get("nextPageToken")
            if not next_token or not isinstance(next_token, str):
                break
            if next_token in seen_tokens:
                raise DriveError("Google Drive appDataFolder pagination returned a repeated nextPageToken.")
            seen_tokens.add(next_token)
            page_token = next_token

        return all_files

    def list_app_data_files_by_prefix(
        self,
        name_prefix: str,
        *,
        max_pages: int = 20,
    ) -> dict[str, dict[str, Any]]:
        """Return ``name -> file`` for appDataFolder files whose name starts with ``name_prefix``.

        Drive's ``name contains`` is a loose match, so every hit is re-checked here. When Drive holds
        several files with the same name the most recently modified one is kept.
        """
        if not name_prefix:
            raise ValueError("name_prefix must not be empty")
        q = f"name contains '{_escape_drive_query_value(name_prefix)}' and trashed = false"
        found: dict[str, dict[str, Any]] = {}
        page_token: str | None = None
        seen_tokens: set[str] = set()

        for _ in range(max(1, max_pages)):
            params: dict[str, str] = {
                "spaces": "appDataFolder",
                "q": q,
                "fields": "nextPageToken,files(id,name,size)",
                "orderBy": "modifiedTime desc",
                "pageSize": "1000",
            }
            if page_token:
                params["pageToken"] = page_token
            url = f"{DRIVE_API_BASE}/files?{urllib.parse.urlencode(params)}"
            resp = self._request_with_auth_retry("GET", url, timeout=30)
            if resp.status != 200:
                raise DriveError(_drive_http_error_message("Failed to list Drive appDataFolder files", resp))
            data = self._parse_json(resp, "list_app_data_files_by_prefix")
            files = data.get("files")
            if isinstance(files, list):
                for item in files:
                    if not isinstance(item, dict):
                        continue
                    name = str(item.get("name") or "")
                    if not item.get("id") or not name.startswith(name_prefix) or name in found:
                        continue
                    found[name] = dict(item)

            next_token = data.get("nextPageToken")
            if not next_token or not isinstance(next_token, str):
                break
            if next_token in seen_tokens:
                raise DriveError("Google Drive appDataFolder pagination returned a repeated nextPageToken.")
            seen_tokens.add(next_token)
            page_token = next_token

        return found

    def download_app_data_file_bytes(self, file_id: str, *, timeout: int = 20) -> bytes:
        """Download one small appDataFolder file. Used for optional extras such as cover images."""
        url = f"{DRIVE_API_BASE}/files/{urllib.parse.quote(file_id)}?alt=media"
        resp = self._request_with_auth_retry("GET", url, timeout=timeout)
        if resp.status == 404:
            raise DriveNotFoundError(_drive_http_error_message(f"Drive file {file_id} not found", resp))
        if resp.status != 200:
            raise DriveError(_drive_http_error_message(f"Failed to download Drive file {file_id}", resp))
        return resp.body

    def trash_drive_file(
        self,
        file_id: str,
        expected_account_email: str,
        expected_manga_key: str,
        expected_chapter_hash: str,
    ) -> dict[str, Any]:
        """Explicitly trash a single verified chapter .cbz backup on Google Drive via PATCH trashed=true.

        NEVER uses HTTP DELETE and NEVER touches appDataFolder.
        """
        cleaned_id = (file_id or "").strip()
        if not cleaned_id or cleaned_id.lower() == "appdatafolder":
            raise DriveTrashDeniedError("Invalid or forbidden Drive file ID for trashing.")

        expected_email_norm = normalize_account_email(expected_account_email)
        if not expected_email_norm:
            raise DriveTrashDeniedError("expected_account_email is required to trash a Drive chapter backup.")
        if not (expected_manga_key or "").strip():
            raise DriveTrashDeniedError("expected_manga_key is required to trash a Drive chapter backup.")
        if not (expected_chapter_hash or "").strip():
            raise DriveTrashDeniedError("expected_chapter_hash is required to trash a Drive chapter backup.")

        tokens = self.load_tokens()
        if not tokens:
            raise DriveAuthError("Not signed in to Google Drive.")

        active_email = self.get_active_account_email(fetch_if_missing=True)
        if not active_email or active_email != expected_email_norm:
            raise DriveTrashDeniedError(
                f"Active Google account '{active_email or 'unknown'}' does not match "
                f"expected account '{expected_email_norm}'."
            )

        if not self.has_drive_file_scope():
            raise DriveTrashDeniedError(
                "Drive Library (drive.file) scope is not active; cannot trash chapter backup."
            )

        get_params = urllib.parse.urlencode(
            {"fields": "id,name,trashed,capabilities(canTrash),appProperties"}
        )
        get_url = f"{DRIVE_API_BASE}/files/{urllib.parse.quote(cleaned_id)}?{get_params}"
        get_resp = self._request_with_auth_retry("GET", get_url, timeout=30)
        if get_resp.status == 404:
            raise DriveNotFoundError(_drive_http_error_message(f"Drive file {cleaned_id} not found", get_resp))
        if get_resp.status != 200:
            raise DriveError(_drive_http_error_message(f"Failed to inspect Drive file {cleaned_id}", get_resp))

        meta = self._parse_json(get_resp, "trash_drive_file(get)")
        if meta.get("trashed") is True:
            raise DriveTrashDeniedError(f"Drive file {cleaned_id} is already trashed.")

        capabilities = meta.get("capabilities")
        if not isinstance(capabilities, dict) or capabilities.get("canTrash") is not True:
            raise DriveTrashDeniedError(
                f"Google Drive denied trash permission (capabilities.canTrash is not true) for {cleaned_id}."
            )

        app_props = meta.get("appProperties")
        if not isinstance(app_props, dict):
            raise DriveTrashDeniedError(f"Drive file {cleaned_id} is missing required appProperties metadata.")

        role = app_props.get("tachimeowmiRole")
        manga_key = app_props.get("tachimeowmiMangaKey")
        chapter_hash = app_props.get("tachimeowmiChapterHash")
        if role != "chapter_cbz":
            raise DriveTrashDeniedError(
                f"Refusing to trash Drive file {cleaned_id}: tachimeowmiRole={role!r} != 'chapter_cbz'."
            )
        if manga_key != expected_manga_key:
            raise DriveTrashDeniedError(
                f"Refusing to trash Drive file {cleaned_id}: tachimeowmiMangaKey mismatch."
            )
        if chapter_hash != expected_chapter_hash:
            raise DriveTrashDeniedError(
                f"Refusing to trash Drive file {cleaned_id}: tachimeowmiChapterHash mismatch."
            )

        patch_url = f"{DRIVE_API_BASE}/files/{urllib.parse.quote(cleaned_id)}?fields=id,name,trashed"
        patch_resp = self._request_with_auth_retry(
            "PATCH",
            patch_url,
            extra_headers={"Content-Type": "application/json; charset=UTF-8"},
            body=json.dumps({"trashed": True}).encode("utf-8"),
            timeout=30,
        )
        if patch_resp.status != 200:
            raise DriveError(_drive_http_error_message(f"Failed to trash Drive file {cleaned_id}", patch_resp))
        result = self._parse_json(patch_resp, "trash_drive_file(patch)")
        if result and result.get("trashed") is False:
            raise DriveError(f"Drive PATCH response did not confirm trashed=true for {cleaned_id}.")
        return {
            "id": str(result.get("id") or cleaned_id),
            "name": str(result.get("name") or meta.get("name") or ""),
            "trashed": True,
        }

    def sync_per_device_with_retry(
        self,
        merge_fn: Callable[[SyncEnvelopeV1 | None], SyncEnvelopeV1],
        *,
        install_id: str,
        known_device_file_id: str | None = None,
        known_legacy_files: dict[str, Any] | None = None,
        max_retries: int = 3,
        skip_if_unchanged: bool = True,
    ) -> PerDeviceSyncResult:
        """Enumerate all appDataFolder envelopes, reduce N-way, and write ONLY this device's file."""
        own_filename = device_sync_filename(install_id)
        tracked_own_id = known_device_file_id or None

        for attempt in range(max_retries + 1):
            listed = self.list_app_data_sync_files()
            decoded_envelopes: list[SyncEnvelopeV1] = []
            own_candidates: list[tuple[dict[str, Any], SyncEnvelopeV1, str]] = []
            legacy_files: dict[str, dict[str, str]] = {}
            retry_missing = False

            for meta in listed:
                fid = str(meta["id"])
                fname = str(meta.get("name") or SYNC_FILENAME)
                try:
                    raw_bytes, etag = self.download_with_etag(fid)
                except DriveNotFoundError:
                    if attempt >= max_retries:
                        raise
                    if fid == tracked_own_id:
                        tracked_own_id = None
                    retry_missing = True
                    break

                try:
                    env = decode_gzip_json(raw_bytes)
                except (
                    UnsupportedSchemaVersionError,
                    ValueError,
                    OSError,
                    gzip.BadGzipFile,
                    json.JSONDecodeError,
                    UnicodeDecodeError,
                ) as exc:
                    raise IncompatibleRemoteSyncError(
                        f"Sync paused: remote file '{fname}' ({fid}) could not be decoded or uses an "
                        f"unsupported schema version ({exc}). All remote and local files were preserved."
                    ) from exc

                decoded_envelopes.append(env)
                if fname == own_filename or (tracked_own_id and fid == tracked_own_id):
                    own_candidates.append((meta, env, etag))
                if fname == SYNC_FILENAME:
                    legacy_files[fid] = {
                        "md5Checksum": str(meta.get("md5Checksum") or ""),
                        "modifiedTime": str(meta.get("modifiedTime") or ""),
                        "contentSha256": hashlib.sha256(raw_bytes).hexdigest(),
                    }

            if retry_missing:
                continue

            old_writer_warning: str | None = None
            if known_legacy_files is not None and legacy_files:
                legacy_changed = False
                for fid, cur_info in legacy_files.items():
                    prev_info = known_legacy_files.get(fid)
                    if not isinstance(prev_info, dict):
                        legacy_changed = True
                        break
                    cur_md5 = cur_info.get("md5Checksum", "")
                    prev_md5 = str(prev_info.get("md5Checksum") or "")
                    cur_mtime = cur_info.get("modifiedTime", "")
                    prev_mtime = str(prev_info.get("modifiedTime") or "")
                    cur_sha = cur_info.get("contentSha256", "")
                    prev_sha = str(prev_info.get("contentSha256") or "")
                    if (
                        (cur_md5 and cur_md5 != prev_md5)
                        or (cur_mtime and cur_mtime != prev_mtime)
                        or (prev_sha and cur_sha and cur_sha != prev_sha)
                    ):
                        legacy_changed = True
                        break
                if legacy_changed:
                    old_writer_warning = (
                        "An older TachiMeowmi version wrote to the legacy sync file "
                        f"({SYNC_FILENAME}). Its changes were merged safely; please update all devices."
                    )

            remote_merged: SyncEnvelopeV1 | None = (
                reduce_envelopes(decoded_envelopes) if decoded_envelopes else None
            )
            merged = merge_fn(remote_merged)

            own_meta: dict[str, Any] | None = None
            own_env: SyncEnvelopeV1 | None = None
            own_etag = ""
            if own_candidates:
                matched_known = next(
                    (c for c in own_candidates if tracked_own_id and str(c[0]["id"]) == tracked_own_id),
                    None,
                )
                own_meta, own_env, own_etag = matched_known if matched_known is not None else own_candidates[0]

            if own_meta is None:
                payload = encode_gzip_json(merged)
                new_id, new_etag = self.create_app_data_file(own_filename, payload)
                return PerDeviceSyncResult(
                    envelope=merged,
                    remote_merged=remote_merged,
                    file_id=new_id,
                    filename=own_filename,
                    etag=new_etag,
                    created=True,
                    skipped=False,
                    retries=attempt,
                    remote_files_count=len(decoded_envelopes),
                    legacy_files=legacy_files,
                    old_writer_warning=old_writer_warning,
                )

            own_file_id = str(own_meta["id"])
            if (
                skip_if_unchanged
                and own_env is not None
                and len(own_candidates) == 1
                and envelopes_content_equal(own_env, merged)
            ):
                return PerDeviceSyncResult(
                    envelope=merged,
                    remote_merged=remote_merged,
                    file_id=own_file_id,
                    filename=own_filename,
                    etag=own_etag,
                    created=False,
                    skipped=True,
                    retries=attempt,
                    remote_files_count=len(decoded_envelopes),
                    legacy_files=legacy_files,
                    old_writer_warning=old_writer_warning,
                )

            payload = encode_gzip_json(merged)
            try:
                new_etag = self.update_app_data_file_if_match(own_file_id, payload, own_etag)
                return PerDeviceSyncResult(
                    envelope=merged,
                    remote_merged=remote_merged,
                    file_id=own_file_id,
                    filename=own_filename,
                    etag=new_etag,
                    created=False,
                    skipped=False,
                    retries=attempt,
                    remote_files_count=len(decoded_envelopes),
                    legacy_files=legacy_files,
                    old_writer_warning=old_writer_warning,
                )
            except ETagConflictError:
                if attempt >= max_retries:
                    raise
            except DriveNotFoundError:
                tracked_own_id = None
                if attempt >= max_retries:
                    raise

        raise ETagConflictError("Exceeded maximum ETag retry attempts during per-device sync.")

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
