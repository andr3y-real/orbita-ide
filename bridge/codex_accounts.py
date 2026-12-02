"""Codex device authorization and account-scoped ChatGPT services."""

import base64
from datetime import datetime
import hashlib
import json
import re
import threading
import time
import uuid
from pathlib import Path
from urllib.error import HTTPError
from urllib.parse import urlencode
from urllib.request import Request

from local_services import BridgeError, atomic_private_write
from openai_compat_provider import OPENAI_HTTP
from token_usage import extract_context_length
from reasoning_options import reasoning_metadata

ISSUER = "https://auth.openai.com"
CLIENT_ID = "app_EMoamEEZ73f0CkXaXp7hrann"
BASE = "https://chatgpt.com/backend-api"
USER_AGENT = "orbita_ide/1.0.15"
RELEASE_METADATA = "https://registry.npmjs.org/-/package/@openai%2fcodex/dist-tags"
CATALOG_TTL = 300
VERSION_TTL = 6 * 60 * 60
SEMVER = re.compile(r"[0-9]+\.[0-9]+\.[0-9]+")
PENDING_CODES = {"authorization_pending", "deviceauth_authorization_pending", "slow_down"}
NETWORK_CODES = {"cf_route_error", "temporarily_unavailable", "server_error", "rate_limit_exceeded"}


class CodexUpstreamError(ValueError):
    def __init__(self, detail):
        code = detail.get("code") or detail.get("type")
        self.pending = code in PENDING_CODES
        self.transient = (code in NETWORK_CODES or detail.get("type") in NETWORK_CODES
                          or isinstance(code, int) and (code == 429 or 500 <= code < 600))
        super().__init__("Codex returned an upstream error.")


def request_json(url, *, headers=None, payload=None, form=False):
    accept = "*/*" if url.startswith(ISSUER + "/") else "application/json"
    headers = {"Accept": accept, "User-Agent": USER_AGENT, **(headers or {})}
    body = None
    if payload is not None:
        body = (urlencode(payload) if form else json.dumps(payload, separators=(",", ":"))).encode()
        headers["Content-Type"] = "application/x-www-form-urlencoded" if form else "application/json"
    with OPENAI_HTTP.open(Request(url, data=body, headers=headers), timeout=18) as response:
        value = json.loads(response.read(4_000_000))
    if not isinstance(value, dict):
        raise ValueError("Invalid Codex response.")
    if isinstance(value.get("error"), dict):
        raise CodexUpstreamError(value["error"])
    return value


def claims(token):
    try:
        encoded = token.split(".")[1]
        value = json.loads(base64.urlsafe_b64decode(encoded + "=" * (-len(encoded) % 4)))
        return value if isinstance(value, dict) else {}
    except (AttributeError, IndexError, ValueError):
        return {}


def credentials(tokens):
    access = tokens.get("access_token")
    if not isinstance(access, str) or not access:
        raise ValueError("Codex returned no access token.")
    return {"access_token": access, "expires_at": time.time() + int(tokens.get("expires_in") or 3600),
            **({"refresh_token": tokens["refresh_token"]} if tokens.get("refresh_token") else {})}


def catalog_entries(payload):
    entries = payload.get("models")
    if not isinstance(entries, list):
        raise ValueError("Codex returned an invalid model catalog.")
    models = {}
    for item in entries:
        if not isinstance(item, dict):
            continue
        slug = item.get("slug")
        if not isinstance(slug, str) or not slug or item.get("visibility", "list") != "list":
            continue
        if item.get("enabled") is False or item.get("disabled") is True:
            continue
        model = {"id": slug, "name": item.get("display_name") or slug,
                 "description": item.get("description") or ""}
        if ctx := extract_context_length(item):
            model["context_length"] = ctx
        model.update(reasoning_metadata(item))
        modalities = item.get("input_modalities")
        if isinstance(modalities, list):
            model["vision"] = "image" in modalities
        models.setdefault(slug, model)
    return list(models.values())


def quota_groups(payload):
    groups = []
    limits = [("Codex", payload.get("rate_limit")), ("Code Review", payload.get("code_review_rate_limit"))]
    for extra in payload.get("additional_rate_limits") or []:
        if isinstance(extra, dict):
            limits.append((extra.get("limit_name") or extra.get("metered_feature") or "Codex",
                           extra.get("rate_limit")))
    for name, limit in limits:
        if not isinstance(limit, dict):
            continue
        buckets = []
        for key, label in (("primary_window", "Primary"), ("secondary_window", "Secondary")):
            window = limit.get(key)
            if not isinstance(window, dict):
                continue
            seconds = window.get("limit_window_seconds")
            if isinstance(seconds, int) and seconds > 0:
                label = (f"{seconds // 86400} d" if seconds % 86400 == 0
                         else f"{seconds // 3600} h" if seconds % 3600 == 0 else f"{seconds // 60} min")
            bucket = {"name": label, "reset_at": window.get("reset_at")}
            used = window.get("used_percent")
            if isinstance(used, (int, float)) and 0 <= used <= 100:
                bucket["remaining_percent"] = 100 - used
            buckets.append(bucket)
        if buckets:
            groups.append({"name": name, "buckets": buckets})
    return groups


class CodexAccounts:
    def __init__(self, state_dir):
        self.path = Path(state_dir) / "codex-accounts.json"
        self.lock = threading.RLock()
        self.version_lock = threading.Lock()
        self.version = ""
        self.version_expires = 0
        self.attempts = {}
        try:
            self.accounts = json.loads(self.path.read_text())
        except FileNotFoundError:
            self.accounts = {}

    def _save(self, accounts):
        atomic_private_write(self.path, json.dumps(accounts, ensure_ascii=False) + "\n", overwrite=True)
        self.accounts = accounts

    def get(self, identifier):
        with self.lock:
            account = self.accounts.get(identifier)
            if account is None:
                raise BridgeError(404, "codex_account_missing", "The Codex account is disconnected.")
            return dict(account)

    def _public(self, account):
        keys = ("id", "models", "catalog_at", "plan")
        return {key: account[key] for key in keys if key in account}

    def status(self):
        with self.lock:
            accounts = [self._public(account) for account in self.accounts.values()]
        return {"accounts": accounts}

    def start(self):
        try:
            value = request_json(ISSUER + "/api/accounts/deviceauth/usercode", payload={"client_id": CLIENT_ID})
            code = value.get("user_code") or value.get("usercode")
            device = value.get("device_auth_id")
            interval = max(1, int(value.get("interval") or 5))
            if not isinstance(code, str) or not code.strip() or not isinstance(device, str) or not device:
                raise ValueError("Missing device code.")
        except HTTPError as error:
            error.close()
            message = ("Enable device code sign-in in ChatGPT security settings."
                       if error.code == 404 else f"Codex rejected the code request (HTTP {error.code}).")
            raise BridgeError(502, "codex_device_start", message) from error
        except (OSError, ValueError) as error:
            raise BridgeError(502, "codex_device_start", "Could not request a Codex device code.") from error
        identifier = uuid.uuid4().hex
        deadline = int(time.time()) + 900
        expires = value.get("expires_at")
        if expires:
            try:
                end = int(expires) if isinstance(expires, (int, float)) else int(
                    datetime.fromisoformat(expires.replace("Z", "+00:00")).timestamp())
                if end > time.time():
                    deadline = min(deadline, end)
            except (AttributeError, ValueError, OverflowError):
                pass
        attempt = {"attempt": identifier, "status": "waiting", "user_code": code,
                   "verification_url": ISSUER + "/codex/device", "expires_at": deadline}
        with self.lock:
            self.attempts = {key: item for key, item in self.attempts.items()
                             if item["expires_at"] + 300 > time.time()}
            self.attempts[identifier] = attempt
        threading.Thread(target=self._authorize, args=(attempt, device, interval), daemon=True).start()
        return dict(attempt)

    def poll(self, identifier, *, cancel=False):
        with self.lock:
            attempt = self.attempts.get(identifier)
            if not attempt:
                raise BridgeError(404, "codex_attempt_missing", "Start a new Codex sign-in.")
            if cancel and attempt["status"] == "waiting":
                attempt["status"] = "cancelled"
            return dict(attempt)

    def _authorize(self, attempt, device, interval):
        stage = "approval"
        try:
            while time.time() < attempt["expires_at"]:
                with self.lock:
                    if attempt["status"] != "waiting":
                        return
                try:
                    grant = request_json(ISSUER + "/api/accounts/deviceauth/token",
                                         payload={"device_auth_id": device, "user_code": attempt["user_code"]})
                    if not grant.get("authorization_code") or not grant.get("code_verifier"):
                        raise ValueError("Missing authorization grant.")
                    break
                except HTTPError as error:
                    error.close()
                    if error.code not in (403, 404, 408, 429) and not 500 <= error.code < 600:
                        raise
                except CodexUpstreamError as error:
                    if not (error.pending or error.transient):
                        raise
                except (OSError, json.JSONDecodeError):
                    pass
                time.sleep(interval)
            else:
                raise ValueError("The code expired. Generate a new one to continue.")
            with self.lock:
                if attempt["status"] != "waiting":
                    return
            stage = "exchange"
            tokens = self._exchange_grant(grant, attempt, interval)
            stage = "account"
            identity = claims(tokens.get("id_token"))
            access_claims = claims(tokens.get("access_token"))
            auth = {**(identity.get("https://api.openai.com/auth") or {}),
                    **(access_claims.get("https://api.openai.com/auth") or {})}
            account_id = auth.get("chatgpt_account_id")
            profile = access_claims.get("https://api.openai.com/profile") or {}
            email = identity.get("email") or profile.get("email") or "ChatGPT"
            user_id = auth.get("chatgpt_user_id") or identity.get("sub") or email
            fresh = credentials(tokens)
            if not account_id or not fresh.get("refresh_token"):
                raise ValueError("OpenAI returned an incomplete Codex session.")
            identifier = "codex_" + hashlib.sha256(f"{account_id}:{user_id}".encode()).hexdigest()[:24]
            with self.lock:
                if attempt["status"] != "waiting":
                    return
                account = {**fresh, "id": identifier, "account_id": account_id,
                           "plan": auth.get("chatgpt_plan_type") or "", "models": [], "catalog_at": 0}
                self._save({**self.accounts, identifier: account})
                attempt.update(status="completed", account_id=identifier)
        except (OSError, ValueError, KeyError, TypeError) as error:
            if isinstance(error, HTTPError):
                error.close()
            with self.lock:
                if attempt["status"] == "waiting":
                    expired = time.time() >= attempt["expires_at"]
                    if expired:
                        message = "The code expired. Generate a new one to continue."
                    elif stage == "exchange":
                        message = "OpenAI could not finish signing in. Generate a new code."
                    elif stage == "account":
                        message = "OpenAI returned an incomplete Codex account."
                    else:
                        message = "OpenAI rejected this device authorization. Generate a new code."
                    attempt.update(status="failed", error=message)

    def _exchange_grant(self, grant, attempt, interval):
        body = {
            "client_id": CLIENT_ID, "grant_type": "authorization_code",
            "code": grant["authorization_code"], "code_verifier": grant["code_verifier"],
            "redirect_uri": ISSUER + "/deviceauth/callback",
        }
        for index in range(3):
            with self.lock:
                if attempt["status"] != "waiting":
                    raise ValueError("Device sign-in cancelled.")
            try:
                return request_json(ISSUER + "/oauth/token", form=True, payload=body)
            except CodexUpstreamError as error:
                if index == 2 or not error.transient:
                    raise
            except HTTPError as error:
                error.close()
                if index == 2 or (error.code != 429 and not 500 <= error.code < 600):
                    raise
            time.sleep(interval)

    def disconnect(self, identifier):
        with self.lock:
            self.get(identifier)
            self._save({key: item for key, item in self.accounts.items() if key != identifier})
        return {"deleted": identifier}

    def headers(self, identifier, rejected=None):
        with self.lock:
            account = self.get(identifier)
            bearer = f"Bearer {account['access_token']}"
            if bearer == rejected or account["expires_at"] <= time.time() + 300:
                try:
                    tokens = request_json(ISSUER + "/oauth/token", form=True, payload={
                        "client_id": CLIENT_ID, "grant_type": "refresh_token",
                        "refresh_token": account["refresh_token"], "scope": "openid email profile offline_access"})
                    account.update(credentials(tokens))
                    self._save({**self.accounts, identifier: account})
                except HTTPError as error:
                    error.close()
                    if error.code in (400, 401, 403):
                        raise BridgeError(401, "codex_reconnect", "Reconnect this Codex account.") from error
                    raise BridgeError(502, "codex_refresh", "Could not refresh the Codex session.") from error
                except (OSError, ValueError) as error:
                    raise BridgeError(502, "codex_refresh", "Could not refresh the Codex session.") from error
            return {"Authorization": f"Bearer {account['access_token']}",
                    "ChatGPT-Account-Id": account["account_id"], "Originator": "orbita_ide",
                    "User-Agent": USER_AGENT}

    def _query(self, identifier, path):
        headers = self.headers(identifier)
        try:
            for index in range(2):
                try:
                    return request_json(BASE + path, headers=headers)
                except HTTPError as error:
                    error.close()
                    if error.code != 401 or index:
                        raise
                    headers = self.headers(identifier, rejected=headers["Authorization"])
        except HTTPError as error:
            raise BridgeError(502, "codex_query", f"Codex returned HTTP {error.code}.") from error
        except (OSError, ValueError) as error:
            raise BridgeError(502, "codex_query", "Could not reach Codex.") from error

    def catalog_version(self, previous=None):
        with self.version_lock:
            if self.version and time.monotonic() < self.version_expires:
                return self.version
            try:
                release = request_json(RELEASE_METADATA).get("latest")
                if not isinstance(release, str) or not SEMVER.fullmatch(release):
                    raise ValueError("Invalid Codex release metadata.")
            except (OSError, ValueError) as error:
                if isinstance(error, HTTPError):
                    error.close()
                cached = self.version or previous
                if isinstance(cached, str) and SEMVER.fullmatch(cached):
                    self.version = cached
                    self.version_expires = time.monotonic() + CATALOG_TTL
                    return cached
                raise BridgeError(503, "codex_version_unavailable",
                                  "Could not get the current Codex release. Try refreshing models.") from error
            self.version = release
            self.version_expires = time.monotonic() + VERSION_TTL
            return release

    def load(self, identifier, *, force=False):
        account = self.get(identifier)
        version = self.catalog_version(account.get("catalog_client_version"))
        if (not force and account["models"] and account.get("catalog_client_version") == version
                and time.time() - account["catalog_at"] < CATALOG_TTL):
            return self._public(account)
        payload = self._query(identifier, "/codex/models?" + urlencode({"client_version": version}))
        try:
            models = catalog_entries(payload)
        except ValueError as error:
            raise BridgeError(502, "codex_catalog", "Codex returned an invalid model catalog.") from error
        with self.lock:
            account = self.get(identifier)
            account.update(models=models, catalog_at=int(time.time()), catalog_client_version=version)
            self._save({**self.accounts, identifier: account})
            return self._public(account)

    def quotas(self, identifier):
        payload = self._query(identifier, "/wham/usage")
        return {"account_id": identifier, "plan": payload.get("plan_type"),
                "groups": quota_groups(payload), "fetched_at": int(time.time())}
