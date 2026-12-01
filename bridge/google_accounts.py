"""Google browser OAuth and the account/model catalog observed in Antigravity IDE."""

from contextlib import closing, contextmanager
import base64
import hashlib
import hmac
import json
import math
import os
from pathlib import Path
import re
import secrets
import sqlite3
import threading
import time
import uuid
from urllib.error import HTTPError
from urllib.parse import urlencode
from urllib.request import HTTPRedirectHandler, Request, build_opener

from local_services import BridgeError
from reasoning_options import levels_from
from token_usage import extract_context_length

AUTH = "https://accounts.google.com/o/oauth2/v2/auth"
TOKEN = "https://oauth2.googleapis.com/token"
PROFILE = "https://openidconnect.googleapis.com/v1/userinfo"
CLOUD = "https://daily-cloudcode-pa.googleapis.com"
SCOPES = ("openid", "email", "https://www.googleapis.com/auth/cloud-platform")
CALLBACK_PATH = "/v1/orbita/google/callback"
START_PATH = "/v1/orbita/google/browser"
TTL = 600
ID_PATTERN = re.compile(r"[A-Za-z0-9._:-]{1,180}")
# Values defined by the Gemini ThinkingLevel request field. The server validates them per model.
THINKING_LEVELS = ("minimal", "low", "medium", "high")
THINKING_CACHE_SECONDS = 24 * 60 * 60


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


GOOGLE_HTTP = build_opener(NoRedirect())


def parse_oauth(doc):
    try:
        values = doc["installed"]
        client_id, secret = values["client_id"], values["client_secret"]
        if (not isinstance(client_id, str) or not client_id.endswith(".apps.googleusercontent.com")
                or not isinstance(secret, str) or not 6 <= len(secret) <= 300):
            raise ValueError
    except (KeyError, TypeError, ValueError) as exc:
        raise ValueError("Use a desktop application type JSON OAuth.") from exc
    return client_id, secret


def oauth_config(path):
    return parse_oauth(json.loads(Path(path).expanduser().read_text(encoding="utf-8"))) if path else None


_DEFAULT_OAUTH_KEY = b"orbita-ide-oauth-runtime-v1"
_DEFAULT_OAUTH_CLIENT_ID_B64 = (
    b"XkJVWERRG1lSVRhWUFgABUUBBgcaWwVXHBpSHRdQWkEXWQYICkcHVRJAWB4XBUAVGR0WAxFeABUODAESSBsHCkMbBBsARk4dGA=="
)
_DEFAULT_OAUTH_CLIENT_SECRET_B64 = b"KD0hOiQ5ACJRXWs4M0FMXmEWOSRFBCEnFQVpLEYYXwUlbA8="


def _decode_runtime_bytes(encoded):
    raw = base64.b64decode(encoded)
    key = _DEFAULT_OAUTH_KEY
    return bytes(byte ^ key[index % len(key)] for index, byte in enumerate(raw)).decode("utf-8")


# Runtime decoding only for the bridge's default public OAuth client,
# avoiding keeping string literals in plain text in the source code.
# Users can override with their own client via --google-oauth-client
# or by the environment variables ORBITA_GOOGLE_CLIENT_ID and ORBITA_GOOGLE_CLIENT_SECRET.
def _default_oauth_client():
    return {
        "installed": {
            "client_id": _decode_runtime_bytes(_DEFAULT_OAUTH_CLIENT_ID_B64),
            "client_secret": _decode_runtime_bytes(_DEFAULT_OAUTH_CLIENT_SECRET_B64),
        }
    }


def server_oauth_config(path):
    if path:
        return oauth_config(path)
    client_id = os.environ.get("ORBITA_GOOGLE_CLIENT_ID")
    client_secret = os.environ.get("ORBITA_GOOGLE_CLIENT_SECRET")
    if client_id is None and client_secret is None:
        return parse_oauth(_default_oauth_client())
    try:
        return parse_oauth({"installed": {"client_id": client_id, "client_secret": client_secret}})
    except ValueError as exc:
        raise ValueError("Configure ORBITA_GOOGLE_CLIENT_ID and ORBITA_GOOGLE_CLIENT_SECRET together on the bridge.") from exc


def request_json(url, *, form=None, body=None, access_token=None):
    headers = {"Accept": "application/json", "User-Agent": "antigravity/2.8.0"}
    if access_token:
        headers["Authorization"] = "Bearer " + access_token
    data = None
    if form is not None:
        data = urlencode(form).encode()
        headers["Content-Type"] = "application/x-www-form-urlencoded"
    elif body is not None:
        data = json.dumps(body).encode()
        headers["Content-Type"] = "application/json"
    try:
        with GOOGLE_HTTP.open(Request(url, data=data, headers=headers), timeout=15) as response:
            value = json.loads(response.read(5_000_000))
            if not isinstance(value, dict):
                raise ValueError("expected object")
            return value
    except HTTPError as exc:
        status = exc.code
        exc.close()
        raise BridgeError(status if status in {401, 403, 429} else 502, "google_http_error",
                          f"Google returned HTTP {status}.") from exc
    except (OSError, ValueError) as exc:
        raise BridgeError(502, "google_connection_error", "Connection to Google failed.") from exc


def encode_challenge(verifier):
    return base64.urlsafe_b64encode(hashlib.sha256(verifier.encode("ascii")).digest()).rstrip(b"=").decode("ascii")


def quota_groups(data):
    groups = data.get("groups") or [{"displayName": "Account quotas", "buckets": data.get("buckets", [])}]
    result = []
    for group in groups:
        rows = []
        for bucket in group.get("buckets", []):
            fraction = bucket.get("remainingFraction")
            percent = round(100 * fraction, 1) if (
                isinstance(fraction, (int, float)) and not isinstance(fraction, bool)
                and math.isfinite(fraction) and 0 <= fraction <= 1
            ) else None
            reset = bucket.get("resetTime")
            if isinstance(reset, dict):
                try:
                    reset = int(reset["seconds"])
                except (TypeError, ValueError, KeyError):
                    reset = None
            rows.append({"id": bucket.get("bucketId"), "name": bucket.get("displayName") or bucket.get("bucketId") or "Quota",
                         "window": bucket.get("window") or "", "remaining_percent": percent,
                         "remaining_amount": bucket.get("remainingAmount"), "reset_at": reset,
                         "description": bucket.get("description") or "", "disabled": bool(bucket.get("disabled"))})
        if rows:
            result.append({"name": group.get("displayName") or "Cotas", "buckets": rows})
    return result


def check_thinking_level(access, project, model, level):
    body = {"project": project, "model": model, "requestId": uuid.uuid4().hex, "request": {
        "contents": [{"role": "user", "parts": [{"text": "Reply OK."}]}],
        "generationConfig": {"maxOutputTokens": 8, "thinkingConfig": {"thinkingLevel": level.upper()}},
    }}
    request = Request(CLOUD + "/v1internal:streamGenerateContent?alt=sse", json.dumps(body).encode(), {
        "Authorization": "Bearer " + access, "Content-Type": "application/json",
        "Accept": "text/event-stream", "User-Agent": "antigravity/2.8.0",
    })

    def rejected(code, message):
        detail = str(message).casefold().replace("_", " ")
        if code in (400, "400", "INVALID_ARGUMENT") and "thinking" in detail and any(
                word in detail for word in ("not supported", "unsupported", "invalid", "unknown", "cannot")):
            return False
        raise BridgeError(502, "google_reasoning_probe_failed", f"Google did not confirm this reasoning level (HTTP {code}).")

    try:
        with GOOGLE_HTTP.open(request, timeout=12) as stream:
            for raw in stream:
                if not raw.startswith(b"data:"):
                    continue
                value = json.loads(raw[5:])
                if isinstance(value.get("error"), dict):
                    return rejected(value["error"].get("code"), value["error"].get("message"))
                response = value.get("response")
                if isinstance(response, dict) and response.get("candidates"):
                    return True
    except HTTPError as error:
        with error:
            try:
                message = json.loads(error.read(32_000)).get("error", {}).get("message")
            except (ValueError, AttributeError):
                message = ""
        return rejected(error.code, message)
    except (OSError, ValueError) as error:
        raise BridgeError(502, "google_reasoning_probe_failed", "Could not verify reasoning with Google. Try again.") from error
    raise BridgeError(502, "google_reasoning_probe_failed", "Google returned no answer for the test.")

def cached_thinking_level(selected, model, models):
    if selected is None or not model:
        return None
    entry = next((item for item in models if item["id"] == model), {})
    return selected if selected in entry.get("thinking_levels", []) else None


def thinking_variants(groups, models):
    variants = {}
    if not isinstance(groups, dict):
        return variants
    for family, group in groups.items():
        if not isinstance(family, str) or not ID_PATTERN.fullmatch(family) or not isinstance(group, dict):
            continue
        levels = group.get("supportedThinkingLevels")
        if not isinstance(levels, list):
            continue
        family_name = group.get("displayName")
        if not isinstance(family_name, str) or not family_name.strip():
            family_name = family
        for order, level in enumerate(levels):
            if not isinstance(level, dict):
                continue
            suffix = level.get("thinkingSuffix")
            if not isinstance(suffix, str) or not re.fullmatch(r"[a-z0-9][a-z0-9_-]{0,23}", suffix):
                continue
            identifier = f"{family}-{suffix}"
            model = models.get(identifier)
            # The group describes selectable levels; each one must also be an enabled model in this account.
            if not isinstance(model, dict) or model.get("disabled") or model.get("supportsThinking") is False:
                continue
            label = level.get("thinkingDisplayName")
            variants.setdefault(identifier, {
                "family": family, "family_name": family_name, "level": suffix,
                "label": label if isinstance(label, str) and label.strip() else suffix, "order": order,
            })
    return variants


def vision_capability(model, identifier):
    for flag in ("supportsVision", "supportsImages", "supportsImageInput", "vision"):
        if isinstance(model.get(flag), bool):
            return model[flag]
    modalities = model.get("inputModalities") or model.get("supportedInputModalities")
    if isinstance(modalities, (list, dict)) and modalities:
        return any("IMAGE" in str(value).upper() for value in modalities)
    # Gemini (excluding text embeddings / speech) and Claude 3+ are multimodal.
    return (identifier.startswith(("gemini-2", "gemini-3", "gemini-4", "claude-3", "claude-sonnet-4", "claude-opus-4"))
            and not any(term in identifier for term in ("tts", "embedding", "audio-only")))


def catalog_ids(value):
    if isinstance(value, str):
        yield value
    elif isinstance(value, dict):
        for child in value.values():
            yield from catalog_ids(child)
    elif isinstance(value, list):
        for child in value:
            yield from catalog_ids(child)


def enabled_model(model):
    return (isinstance(model, dict) and not model.get("disabled") and not model.get("hidden")
            and model.get("available") is not False and model.get("isAvailable") is not False)


def ide_models(data, *, include_service_models=False):
    models = data.get("models") or {}
    if not isinstance(models, dict):
        return []
    default = data.get("defaultAgentModelId")
    variants = thinking_variants(data.get("groupedModels"), models)
    order = [identifier for section in data.get("agentModelSorts", [])
             if isinstance(section, dict) for group in section.get("groups", [])
             if isinstance(group, dict) for identifier in catalog_ids(group.get("modelIds"))]
    tiers = list(catalog_ids(data.get("tieredModelIds")))
    has_order = bool(order or tiers)
    order.extend(catalog_ids(default))
    order.extend(tiers)
    if include_service_models:
        order.extend(models)
    else:
        dedicated = set(catalog_ids(data.get("imageGenerationModelIds")))
        dedicated.update(catalog_ids(data.get("audioTranscriptionModelIds")))
        # Ranking and subscription tiers can omit models the catalog marks as chat-capable.
        order.extend(identifier for identifier, model in models.items()
                     if identifier not in dedicated and enabled_model(model) and (
                         model.get("recommended") is True or isinstance(model.get("supportsThinking"), bool)
                         or (model.get("displayName") and model.get("quotaInfo"))))
        if not has_order or not any(enabled_model(models.get(identifier)) for identifier in order):
            helpers = dedicated | set(catalog_ids({key: data.get(key) for key in (
                "commandModelIds", "mqueryModelIds", "webSearchModelIds", "commitMessageModelIds")}))
            order.extend(identifier for identifier in models if identifier not in helpers)
    result = []
    for identifier in dict.fromkeys(order):
        if not ID_PATTERN.fullmatch(identifier):
            continue
        model = models.get(identifier)
        if not enabled_model(model):
            continue
        entry = {"id": identifier, "name": model.get("displayName") or identifier,
                 "default": identifier == default, "description": model.get("description") or "",
                 "supports_thinking": identifier in variants or model.get("supportsThinking") is True,
                 "vision": vision_capability(model, identifier)}
        ctx = extract_context_length(model)
        if ctx > 0:
            entry["context_length"] = ctx
        if identifier in variants:
            entry["thinking"] = variants[identifier]
        elif entry["supports_thinking"]:
            levels = levels_from(model.get("supportedThinkingLevels") or model.get("thinkingLevels"))
            if not levels and model.get("thinkingLevel") is not None:
                entry["can_detect_reasoning"] = True
            if levels:
                entry["thinking_levels"] = levels
        result.append(entry)
    return result


class GoogleAccounts:
    def __init__(self, state, config=None):
        self.config_path = state / "google-client.json"
        self.config = config or (oauth_config(self.config_path) if self.config_path.is_file() else None)
        self.path = state / "google-accounts.sqlite3"
        self.lock = threading.RLock()
        self.attempts = {}
        self.catalog_at = {}
        self.reasoning_checks = set()
        with self.db() as db:
            db.executescript("""
                CREATE TABLE IF NOT EXISTS accounts (
                    id TEXT PRIMARY KEY, email TEXT NOT NULL, access TEXT NOT NULL, refresh TEXT NOT NULL,
                    expires REAL NOT NULL, project TEXT, models TEXT, model TEXT, image_models TEXT
                );
                CREATE TABLE IF NOT EXISTS selection (slot INTEGER PRIMARY KEY CHECK(slot=1), account TEXT);
                CREATE TABLE IF NOT EXISTS failover_settings (
                    id INTEGER PRIMARY KEY CHECK(id=1), enabled INTEGER NOT NULL, priority TEXT NOT NULL
                );
                CREATE TABLE IF NOT EXISTS model_thinking (
                    account TEXT NOT NULL, model TEXT NOT NULL, level TEXT NOT NULL,
                    PRIMARY KEY(account,model)
                );
            """)
        with self.db() as db:
            if not any(column["name"] == "image_models" for column in db.execute("PRAGMA table_info(accounts)")):
                db.execute("ALTER TABLE accounts ADD COLUMN image_models TEXT")
        os.chmod(self.path, 0o600)

    @contextmanager
    def db(self):
        with closing(sqlite3.connect(self.path, timeout=6)) as db:
            db.row_factory = sqlite3.Row
            with db:
                yield db

    def required(self):
        if not self.config:
            raise BridgeError(503, "google_client_required",
                              "Set up the Órbita bridge before signing in with Google.")

    def start(self, port):
        self.required()
        state, verifier = secrets.token_urlsafe(32), secrets.token_urlsafe(48)
        with self.lock:
            now = time.monotonic()
            self.attempts = {key: value for key, value in self.attempts.items() if value["expires"] > now}
            if len(self.attempts) >= 8:
                raise BridgeError(429, "login_already_pending", "Wait for previous logins to expire.")
            self.attempts[state] = {"verifier": verifier, "port": port, "expires": now + TTL, "status": "pending"}
        return {"attempt": state, "url": f"http://127.0.0.1:{port}{START_PATH}?{urlencode({'state': state})}",
                "expires_in": TTL}

    def attempt(self, state):
        item = self.attempts.get(state)
        if not item or time.monotonic() > item["expires"]:
            raise BridgeError(404, "google_login_expired", "Login attempt timed out.")
        return item

    def login_url(self, state, port):
        self.required()
        with self.lock:
            item = self.attempt(state)
            if item["status"] != "pending" or item["port"] != port:
                raise BridgeError(409, "google_login_invalid", "Login attempt is not available.")
            item["status"] = "opened"
            return AUTH + "?" + urlencode({
                "client_id": self.config[0], "redirect_uri": self.callback_url(port),
                "response_type": "code", "scope": " ".join(SCOPES), "access_type": "offline",
                "prompt": "consent select_account", "state": state, "code_challenge_method": "S256",
                "code_challenge": encode_challenge(item["verifier"]),
            })

    @staticmethod
    def callback_url(port):
        return f"http://127.0.0.1:{port}{CALLBACK_PATH}"

    def login_result(self, state):
        with self.lock:
            item = self.attempt(state)
            return {key: item[key] for key in ("status", "account_id", "error") if key in item}

    def finish_login(self, state, code, cookie, port):
        self.required()
        if not state or not cookie or not hmac.compare_digest(state, cookie):
            raise BridgeError(400, "google_login_state", "Browser session does not match login.")
        with self.lock:
            item = self.attempt(state)
            if item["status"] != "opened" or item["port"] != port:
                raise BridgeError(409, "google_login_invalid", "The login attempt has already been used.")
            verifier = item.pop("verifier")
            client = self.config
            item["status"] = "exchanging"
        try:
            if not code:
                raise BridgeError(400, "google_login_cancelled", "Login has been canceled in the browser.")
            token = request_json(TOKEN, form={
                "grant_type": "authorization_code", "code": code, "client_id": client[0],
                "client_secret": client[1], "redirect_uri": self.callback_url(port), "code_verifier": verifier,
            })
            access = token.get("access_token")
            if not isinstance(access, str) or not access:
                raise BridgeError(502, "google_invalid_token", "Google did not return a usable session.")
            profile = request_json(PROFILE, access_token=access)
            subject, email = profile.get("sub"), profile.get("email")
            if (not isinstance(subject, str) or not ID_PATTERN.fullmatch(subject)
                    or not isinstance(email, str) or not 1 <= len(email) <= 254
                    or profile.get("email_verified") is not True):
                raise BridgeError(403, "google_unverified_account", "Google has not confirmed the identity of the account.")
            with self.lock, self.db() as db:
                if self.config != client or self.attempts.get(state) is not item:
                    raise BridgeError(409, "google_client_changed", "Client OAuth has changed. Start another login.")
                old = db.execute("SELECT refresh FROM accounts WHERE id=?", (subject,)).fetchone()
                refresh = token.get("refresh_token") or (old["refresh"] if old else None)
                if not refresh:
                    raise BridgeError(403, "google_missing_refresh", "Allow offline access on Google.")
                values = (subject, email, access, refresh, time.time() + int(token.get("expires_in", 3600)))
                db.execute("""INSERT INTO accounts(id,email,access,refresh,expires) VALUES(?,?,?,?,?)
                    ON CONFLICT(id) DO UPDATE SET email=excluded.email,access=excluded.access,
                    refresh=excluded.refresh,expires=excluded.expires""", values)
                db.execute("INSERT OR IGNORE INTO selection VALUES(1,?)", (subject,))
            with self.lock:
                item.update(status="connected", account_id=subject)
        except (BridgeError, ValueError, TypeError) as exc:
            message = str(exc) if isinstance(exc, BridgeError) else "Google returned an unexpected login format."
            with self.lock:
                item.update(status="failed", error=message)
            raise BridgeError(400, "google_login_failed", message) from exc
        return subject

    def status(self):
        with self.db() as db:
            selection = db.execute("SELECT account FROM selection WHERE slot=1").fetchone()
            rows = db.execute("""
                SELECT a.id,a.email,a.models,a.model,a.project,t.level FROM accounts a
                LEFT JOIN model_thinking t ON t.account=a.id AND t.model=a.model ORDER BY a.email
            """).fetchall()
        accounts = []
        for row in rows:
            models = json.loads(row["models"] or "[]")
            accounts.append({"id": row["id"], "email": row["email"], "model": row["model"], "models": models,
                             "thinking_level": cached_thinking_level(row["level"], row["model"], models),
                             "service_ready": bool(row["project"] and row["model"])})
        active_id = selection["account"] if selection else None
        active = next((account for account in accounts if account["id"] == active_id), {})
        return {"configured": bool(self.config), "accounts": accounts, "active_account": active_id,
                "active_model": active.get("model"), "thinking_level": active.get("thinking_level")}

    def get(self, identifier):
        with self.db() as db:
            row = db.execute("SELECT * FROM accounts WHERE id=?", (identifier,)).fetchone()
            if not row:
                raise BridgeError(404, "google_account_missing", "Google account is not connected.")
            return dict(row)

    def access(self, identifier):
        self.required()
        with self.lock:
            row = self.get(identifier)
            if row["expires"] > time.time() + 90:
                return row["access"]
            token = request_json(TOKEN, form={"grant_type": "refresh_token", "refresh_token": row["refresh"],
                                             "client_id": self.config[0], "client_secret": self.config[1]})
            if not token.get("access_token"):
                raise BridgeError(502, "google_refresh_failed", "Reconnect the Google account.")
            with self.db() as db:
                db.execute("UPDATE accounts SET access=?,refresh=?,expires=? WHERE id=?", (
                    token["access_token"], token.get("refresh_token") or row["refresh"],
                    time.time() + int(token.get("expires_in", 3600)), identifier,
                ))
            return token["access_token"]

    def cloud(self, identifier, action, body):
        return request_json(f"{CLOUD}/v1internal:{action}", body=body, access_token=self.access(identifier))

    def load_project(self, identifier):
        row = self.get(identifier)
        metadata = {"ideType": "ANTIGRAVITY", "platform": "PLATFORM_UNSPECIFIED", "pluginType": "GEMINI"}
        args = {"metadata": metadata}
        if row["project"]:
            args["cloudaicompanionProject"] = row["project"]
        data = self.cloud(identifier, "loadCodeAssist", args)
        project = data.get("cloudaicompanionProject")
        if isinstance(project, dict):
            project = project.get("id")
        if not isinstance(project, str) or not project:
            tiers = data.get("allowedTiers") or []
            tier_id = next((t.get("id") for t in tiers if isinstance(t, dict) and t.get("isDefault") and t.get("id")), "free-tier")
            onboard = self.cloud(identifier, "onboardUser", {"tierId": tier_id, "metadata": metadata})
            resp = onboard.get("response") if isinstance(onboard.get("response"), dict) else onboard
            proj_obj = resp.get("cloudaicompanionProject")
            project = proj_obj.get("id") if isinstance(proj_obj, dict) else proj_obj
        if not isinstance(project, str) or not project:
            raise BridgeError(403, "google_project_missing",
                              "The account entered Google, but Code Assist did not award a project to this client.")
        with self.db() as db:
            db.execute("""UPDATE accounts SET project=?,
                models=CASE WHEN project IS ? THEN models ELSE NULL END,
                model=CASE WHEN project IS ? THEN model ELSE NULL END WHERE id=?""",
                       (project, project, project, identifier))
        return project

    def load(self, identifier, *, force=True):
        if not force and time.monotonic() - self.catalog_at.get(identifier, float("-inf")) < 300:
            account = next((item for item in self.status()["accounts"] if item["id"] == identifier), None)
            if account is not None:
                return {**account, "account_id": identifier}
        project = self.load_project(identifier)
        catalog = self.cloud(identifier, "fetchAvailableModels", {"project": project})
        models = ide_models(catalog)
        available = {model["id"] for model in ide_models(catalog, include_service_models=True)}
        image_models = [identifier for identifier in dict.fromkeys(catalog_ids(catalog.get("imageGenerationModelIds")))
                        if identifier in available]
        if not image_models:
            image_models = [identifier for identifier in sorted(available) if "image" in identifier.casefold()]
        available = {model["id"] for model in models}
        with self.db() as db:
            db.execute("BEGIN IMMEDIATE")
            row = db.execute("SELECT project,model,models FROM accounts WHERE id=?", (identifier,)).fetchone()
            if not row or row["project"] != project:
                raise BridgeError(409, "google_project_changed", "The account has changed. Update the catalogue.")
            cached = {model["id"]: model for model in json.loads(row["models"] or "[]")}
            for model in models:
                saved = cached.get(model["id"], {})
                checked = saved.get("reasoning_checked_at", 0)
                if model.get("can_detect_reasoning") and time.time() - checked < THINKING_CACHE_SECONDS:
                    model.update(thinking_levels=saved["thinking_levels"], reasoning_checked_at=checked)
            selected = row["model"] if row["model"] in available else next(
                (model["id"] for model in models if model["default"]), models[0]["id"] if models else None,
            )
            db.execute("UPDATE accounts SET models=?,model=?,image_models=? WHERE id=?",
                       (json.dumps(models, ensure_ascii=False), selected, json.dumps(image_models), identifier))
            level = db.execute("SELECT level FROM model_thinking WHERE account=? AND model=?",
                               (identifier, selected)).fetchone()
        self.catalog_at[identifier] = time.monotonic()
        return {"account_id": identifier, "models": models, "model": selected,
                "thinking_level": cached_thinking_level(level["level"] if level else None, selected, models)}

    def detect_reasoning(self, identifier, model):
        key = (identifier, model)
        with self.lock:
            if key in self.reasoning_checks:
                raise BridgeError(409, "google_reasoning_busy", "Reasoning detection is already running for this model.")
            self.reasoning_checks.add(key)
        try:
            row = self.get(identifier)
            entry = next((item for item in json.loads(row["models"] or "[]") if item["id"] == model), None)
            if not entry or not entry.get("supports_thinking") or not row["project"]:
                raise BridgeError(400, "google_thinking_invalid", "This account does not advertise reasoning for this model.")
            checked = entry.get("reasoning_checked_at", 0)
            if (entry.get("thinking_levels") and not checked) or time.time() - checked < THINKING_CACHE_SECONDS:
                return {"model": model, "thinking_levels": entry.get("thinking_levels", [])}
            if not entry.get("can_detect_reasoning"):
                return {"model": model, "thinking_levels": []}
            access = self.access(identifier)
            levels = [level for level in THINKING_LEVELS if check_thinking_level(access, row["project"], model, level)]
            with self.db() as db:
                db.execute("BEGIN IMMEDIATE")
                current = db.execute("SELECT project,models FROM accounts WHERE id=?", (identifier,)).fetchone()
                if not current or current["project"] != row["project"]:
                    raise BridgeError(409, "google_project_changed", "This account changed during detection. Refresh its models.")
                models = json.loads(current["models"] or "[]")
                target = next((item for item in models if item["id"] == model), None)
                if not target:
                    raise BridgeError(409, "google_model_changed", "This model is no longer available on this account.")
                if target.get("can_detect_reasoning"):
                    target.update(thinking_levels=levels, reasoning_checked_at=int(time.time()))
                    db.execute("UPDATE accounts SET models=? WHERE id=?", (json.dumps(models, ensure_ascii=False), identifier))
                return {"model": model, "thinking_levels": target.get("thinking_levels", [])}
        finally:
            with self.lock:
                self.reasoning_checks.remove(key)

    def quotas(self, identifier):
        project = self.get(identifier)["project"] or self.load_project(identifier)
        data = self.cloud(identifier, "retrieveUserQuotaSummary", {"project": project})
        return {"account_id": identifier, "groups": quota_groups(data), "fetched_at": int(time.time())}

    def select(self, identifier, model=None, thinking_level=None):
        with self.db() as db:
            db.execute("BEGIN IMMEDIATE")
            row = db.execute("SELECT model,models FROM accounts WHERE id=?", (identifier,)).fetchone()
            if row is None:
                raise BridgeError(404, "google_account_missing", "Google account is not connected.")
            if model is not None or thinking_level is not None:
                selected = model if model is not None else row["model"]
                models = {entry["id"]: entry for entry in json.loads(row["models"] or "[]")}
                if selected not in models:
                    raise BridgeError(400, "google_model_invalid", "The model is not in the catalog for this account.")
                if thinking_level is not None:
                    levels = models[selected].get("thinking_levels", [])
                    if thinking_level and thinking_level not in levels:
                        raise BridgeError(400, "google_thinking_invalid",
                                          "This level of reasoning is not available for the selected model.")
                    if thinking_level:
                        db.execute("INSERT OR REPLACE INTO model_thinking VALUES (?,?,?)",
                                   (identifier, selected, thinking_level))
                    else:
                        db.execute("DELETE FROM model_thinking WHERE account=? AND model=?", (identifier, selected))
                db.execute("UPDATE accounts SET model=? WHERE id=?", (selected, identifier))
            db.execute("INSERT INTO selection VALUES(1,?) ON CONFLICT(slot) DO UPDATE SET account=excluded.account",
                       (identifier,))
        return self.status()

    def disconnect(self, identifier):
        with self.lock, self.db() as db:
            db.execute("DELETE FROM model_thinking WHERE account=?", (identifier,))
            db.execute("DELETE FROM accounts WHERE id=?", (identifier,))
            db.execute("DELETE FROM selection WHERE account=?", (identifier,))
        return self.status()

    def failover_settings(self, data=None):
        data = data or {}
        with self.db() as db:
            stored = db.execute("SELECT enabled,priority FROM failover_settings WHERE id=1").fetchone()
            enabled = bool(stored["enabled"]) if stored else True
            priority = json.loads(stored["priority"]) if stored else []
            accounts = db.execute("SELECT id,email FROM accounts ORDER BY rowid").fetchall()
            known = {row["id"] for row in accounts}
            priority = [key for key in priority if key in known]
            if "enabled" in data:
                if not isinstance(data["enabled"], bool):
                    raise ValueError("Inform whether automatic switching is active.")
                enabled = data["enabled"]
            if "priority" in data:
                order = data["priority"]
                if not isinstance(order, list) or any(not isinstance(key, str) or key not in known for key in order):
                    raise ValueError("Select only connected accounts.")
                priority = list(dict.fromkeys(order))
            priority.extend(row["id"] for row in accounts if row["id"] not in priority)
            if data:
                db.execute("INSERT OR REPLACE INTO failover_settings VALUES (1,?,?)", (enabled, json.dumps(priority)))
        by_id = {row["id"]: row["email"] for row in accounts}
        return {"enabled": enabled, "accounts": [{"id": key, "email": by_id[key]} for key in priority]}

    def vision_selection(self, selected):
        row = self.get(selected["account_id"])
        models = json.loads(row["models"] or "[]")
        candidates = [model for model in models if vision_capability(model, model["id"])]
        if any(model["id"] == selected["model"] for model in candidates):
            return selected
        model = next((model for model in candidates if model.get("default")), candidates[0] if candidates else None)
        if model is None:
            raise BridgeError(409, "vision_required", "Update a Google account's catalog with a vision template.")
        return {**{key: value for key, value in selected.items() if key != "thinking_level"}, "model": model["id"]}

    def web_selection(self, selected):
        if selected["model"].startswith("gemini-"):
            return selected
        row = self.get(selected["account_id"])
        models = json.loads(row["models"] or "[]")
        candidate = next((entry for entry in models if entry["id"].startswith(("gemini-3", "gemini-4"))), None)
        if candidate is None:
            return selected
        return {**{key: value for key, value in selected.items() if key != "thinking_level"}, "model": candidate["id"]}

    def fallback_accounts(self, selected, tried):
        settings = self.failover_settings()
        if not settings["enabled"]:
            return
        for index, account in enumerate(settings["accounts"], 1):
            if account["id"] in tried:
                continue
            row = self.get(account["id"])
            models = json.loads(row["models"] or "[]")
            if not row["project"] or not any(model["id"] == selected["model"] for model in models):
                continue
            try:
                entitlement = self.cloud(account["id"], "loadCodeAssist", {
                    "cloudaicompanionProject": row["project"],
                    "metadata": {"ideType": "ANTIGRAVITY", "platform": "PLATFORM_UNSPECIFIED", "pluginType": "GEMINI"},
                }).get("paidTier") or {}
                if entitlement.get("id") not in {"g1-pro-tier", "g1-ultra-tier"}:
                    continue
                groups = self.quotas(account["id"])["groups"]
            except BridgeError:
                continue
            buckets = [bucket for group in groups for bucket in group["buckets"] if not bucket["disabled"]]
            prefix = "gemini-" if selected["model"].startswith("gemini-") else "3p-"
            applicable = [bucket for bucket in buckets if (bucket.get("id") or "").startswith(prefix)]
            known = [bucket["remaining_percent"] for bucket in (applicable or buckets)
                     if bucket["remaining_percent"] is not None]
            if not known or any(percent <= 0 for percent in known):
                continue
            yield {**selected, "account_id": account["id"], "project": row["project"]}, index

    def selection(self):
        with self.db() as db:
            row = db.execute("""
                SELECT a.id,a.model,a.project,a.models,t.level FROM selection s
                JOIN accounts a ON a.id=s.account
                LEFT JOIN model_thinking t ON t.account=a.id AND t.model=a.model
                WHERE s.slot=1
            """).fetchone()
        if not row or not row["model"] or not row["project"]:
            raise BridgeError(503, "google_model_required", "Connect a Google account, upload the catalog and choose a model.")
        self.required()
        selected = {"account_id": row["id"], "model": row["model"], "project": row["project"]}
        level = cached_thinking_level(row["level"], row["model"], json.loads(row["models"] or "[]"))
        if level is not None:
            selected["thinking_level"] = level
        return selected
