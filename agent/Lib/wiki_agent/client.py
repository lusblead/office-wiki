"""Bounded Agent API client. No UI, admin or review routes are supported."""

from dataclasses import dataclass
import hashlib
import json
import os
from pathlib import Path
import re
import stat
import threading
import time
import uuid

import httpx

from . import windows

API = "/api/wiki/v1"
MAX_BODY = 1_048_576
MAX_RESPONSE = 2_097_152
ID_PATTERN = r"[A-Za-z0-9][A-Za-z0-9._:-]{0,127}"
KEY_PATTERN = r"[A-Za-z0-9][A-Za-z0-9._-]{0,79}"


class AgentError(Exception):
    def __init__(self, code, status=None, *, diagnostics=None):
        self.code = code if re.fullmatch(r"[A-Z][A-Z0-9_]{0,79}", str(code)) else "REMOTE_ERROR"
        self.status = status
        self.diagnostics = diagnostics or {}
        super().__init__(self.code)


def canonical(value):
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":"), allow_nan=False).encode("utf-8")


def digest(value):
    return "sha256:" + hashlib.sha256(canonical(value)).hexdigest()


def no_reparse(path):
    path = Path(path)
    if not path.is_absolute():
        raise AgentError("ABSOLUTE_PATH_REQUIRED")
    for ancestor in (path, *path.parents):
        try:
            details = ancestor.lstat()
        except FileNotFoundError:
            continue
        if stat.S_ISLNK(details.st_mode) or getattr(details, "st_file_attributes", 0) & stat.FILE_ATTRIBUTE_REPARSE_POINT:
            raise AgentError("REPARSE_POINT_REJECTED")


def read_json(path, limit=MAX_BODY):
    no_reparse(path)
    with Path(path).open("rb") as stream:
        data = stream.read(limit + 1)
    if len(data) > limit:
        raise AgentError("INPUT_TOO_LARGE")
    try:
        return json.loads(data.decode("utf-8-sig"))
    except (ValueError, UnicodeError):
        raise AgentError("INVALID_JSON") from None


@dataclass(frozen=True)
class Profile:
    root: Path
    app: str
    credential: str
    prefix: str
    namespace: str = "shared.local"
    purpose: str = "interactive_assistance"
    environment: str = "personal"

    @classmethod
    def load(cls, path):
        path = Path(path).absolute()
        no_reparse(path)
        windows.assert_private(path.parent)
        windows.assert_private(path)
        value = read_json(path, 8192)
        fields = {"format", "environment", "agentAppId", "credentialId", "credentialPrefix",
                  "namespaceId", "purpose", "personalRoot"}
        if not isinstance(value, dict) or set(value) != fields or value["format"] != "wiki-agent-profile/v1":
            raise AgentError("INVALID_PROFILE")
        app, credential, prefix = value["agentAppId"], value["credentialId"], value["credentialPrefix"]
        root = path.parent.parent
        if (value["environment"] != "personal" or app != "app.codex.wiki.personal.readonly"
                or root != Path(os.environ["LOCALAPPDATA"]) / "SharedKnowledgeWiki" / "office-local"
                or path.parent.name != "profiles" or value["personalRoot"] != str(root)
                or prefix != "SharedKnowledgeWiki.Personal/office-local/"
                or not isinstance(credential, str) or not re.fullmatch(ID_PATTERN, credential)):
            raise AgentError("PERSONAL_BINDING_REJECTED")
        windows.assert_private(root)
        if value["namespaceId"] != "shared.local" or value["purpose"] != "interactive_assistance":
            raise AgentError("PROFILE_SCOPE_REJECTED")
        return cls(root, app, credential, prefix, environment="personal")

    @property
    def endpoint(self):
        return self.root / "runtime" / "endpoint.json"

    @property
    def commands(self):
        return self.root / "agent-commands" / self.app

    @property
    def binding(self):
        return {"app": self.app, "credential": self.credential, "prefix": self.prefix,
                "namespace": self.namespace, "purpose": self.purpose, "endpointFile": str(self.endpoint),
                **({"environment": "personal"} if self.environment == "personal" else {})}


class WikiClient:
    def allow_request(self, method, route):
        # Live and recovered calls share this boundary.
        read = rf"/(?:capabilities|overview|pages/{ID_PATTERN}/revisions/[1-9][0-9]*)"
        if not ((method == "GET" and re.fullmatch(read, route)) or
                (method == "POST" and route in {"/snapshots", "/search"})):
            raise AgentError("READ_ONLY_PROFILE")

    def __init__(self, profile, *, transport=None, secret_reader=windows.read_credential, private_check=windows.assert_private):
        self.profile = profile
        self.secret_reader = secret_reader
        self.private_check = private_check
        self.http = httpx.Client(transport=transport, trust_env=False, follow_redirects=False,
                                 timeout=httpx.Timeout(10, connect=3))
        self.lock = threading.RLock()

    def close(self):
        self.http.close()

    def discover(self):
        self.private_check(self.profile.endpoint)
        value = read_json(self.profile.endpoint, 8192)
        if not isinstance(value, dict) or not re.fullmatch(r"http://127\.0\.0\.1:([1-9][0-9]{0,4})", str(value.get("baseUrl", ""))):
            raise AgentError("UNSAFE_DISCOVERY")
        if int(value["baseUrl"].rsplit(":", 1)[1]) > 65535:
            raise AgentError("UNSAFE_DISCOVERY")
        if not isinstance(value.get("pid"), int) or value["pid"] <= 0 or not re.fullmatch(r"[a-z][a-z0-9_]{2,127}", str(value.get("instanceId", ""))):
            raise AgentError("UNSAFE_DISCOVERY")
        if value.get("protocolMin") != 1 or value.get("protocolMax") != 1:
            raise AgentError("PROTOCOL_MISMATCH")
        return value

    def request_timeout(self, method, route, *, search_auth=False):
        return (httpx.Timeout(3, connect=1) if search_auth else
                httpx.Timeout(20, connect=1, write=3, pool=1) if method == 'POST' and route == '/search' else
                httpx.Timeout(10, connect=3))

    def send(self, base, method, route, *, headers=None, body=None, params=None, search_auth=False):
        raw = None if body is None else canonical(body)
        if raw is not None and len(raw) > MAX_BODY:
            raise AgentError("INPUT_TOO_LARGE")
        started = time.monotonic()
        phase = 'bootstrap' if route == '/auth/token' else 'instanceCheck' if route == '/meta' else 'search' if route == '/search' else 'request'
        timeout = self.request_timeout(method, route, search_auth=search_auth)
        try:
            with self.http.stream(method, base + API + route, headers=headers, content=raw, params=params, timeout=timeout) as response:
                chunks, size = [], 0
                for chunk in response.iter_bytes():
                    size += len(chunk)
                    if size > MAX_RESPONSE:
                        raise AgentError("RESPONSE_TOO_LARGE", response.status_code)
                    chunks.append(chunk)
                try:
                    value = json.loads(b"".join(chunks))
                except (ValueError, UnicodeError):
                    raise AgentError("INVALID_REMOTE_JSON", response.status_code) from None
                if not 200 <= response.status_code < 300:
                    code = value.get("code", "REMOTE_ERROR") if isinstance(value, dict) else "REMOTE_ERROR"
                    raise AgentError(code, response.status_code)
                if not isinstance(value, dict):
                    raise AgentError("INVALID_REMOTE_JSON", response.status_code)
                return value
        except httpx.HTTPError as failure:
            kinds = ((httpx.ConnectTimeout, 'CONNECT_TIMEOUT'), (httpx.ReadTimeout, 'READ_TIMEOUT'),
                     (httpx.WriteTimeout, 'WRITE_TIMEOUT'), (httpx.PoolTimeout, 'POOL_TIMEOUT'),
                     (httpx.ConnectError, 'CONNECT_ERROR'), (httpx.ReadError, 'READ_ERROR'),
                     (httpx.WriteError, 'WRITE_ERROR'), (httpx.ProtocolError, 'PROTOCOL_ERROR'))
            kind = next((name for cls, name in kinds if isinstance(failure, cls)), 'HTTP_ERROR')
            # POST commands may have committed. Never replace their outcome-unknown contract.
            durable = method == 'POST' and route != '/search'
            code = 'TRANSPORT_OUTCOME_UNKNOWN' if durable else 'TRANSPORT_' + kind
            raise AgentError(code, diagnostics={'transport_kind': kind, 'phase': phase,
                             'elapsed_ms': round((time.monotonic() - started) * 1000, 3)}) from None

    def authenticate(self, *, search=False):
        endpoint = self.discover()
        try:
            secret = self.secret_reader(self.profile.prefix, self.profile.app, self.profile.credential)
        except Exception:
            raise AgentError("CREDENTIAL_UNAVAILABLE") from None
        try:
            token = self.send(endpoint["baseUrl"], "POST", "/auth/token",
                              headers={"X-Wiki-Bootstrap-Credential": secret, "Content-Type": "application/json",
                                       "Idempotency-Key": "auth-" + uuid.uuid4().hex},
                              body={"agentAppId": self.profile.app, "credentialId": self.profile.credential,
                                    "purpose": self.profile.purpose}, search_auth=search)
        finally:
            secret = None
        if not isinstance(token.get("accessToken"), str) or not token["accessToken"]:
            raise AgentError("INVALID_AUTH_RESPONSE")
        scopes = token.get("scopes", [])
        if self.profile.environment == "personal" and (not isinstance(scopes, list)
                or not scopes or any(scope not in {"wiki.meta", "wiki.read", "wiki.search"} for scope in scopes)):
            raise AgentError("OVERPRIVILEGED_CREDENTIAL_REJECTED")
        if "wiki.admin" in scopes or "wiki.review" in scopes:
            raise AgentError("OVERPRIVILEGED_CREDENTIAL_REJECTED")
        headers = {"Authorization": "Bearer " + token["accessToken"], "Content-Type": "application/json"}
        meta = self.send(endpoint["baseUrl"], "GET", "/meta", headers=headers, search_auth=search)
        if meta.get("instanceId") != endpoint["instanceId"]:
            raise AgentError("INSTANCE_MISMATCH")
        return endpoint["baseUrl"], headers

    def envelope(self, command_id, method, route, body):
        if not isinstance(command_id, str) or not re.fullmatch(KEY_PATTERN, command_id):
            raise AgentError("INVALID_COMMAND_ID")
        self.allow_request(method, route)
        request = {"binding": self.profile.binding, "method": method, "route": route, "body": body}
        if len(canonical(body)) > MAX_BODY:
            raise AgentError("INPUT_TOO_LARGE")
        return {"format": "wiki-agent-command/v1", "state": "PREPARED", "commandId": command_id,
                "request": request, "requestHash": digest(request)}

    def prepare(self, command_id, method, route, body):
        entry = self.envelope(command_id, method, route, body)
        directory = self.profile.commands
        no_reparse(directory)
        directory.mkdir(parents=True, exist_ok=True)
        self.private_check(directory)
        path = directory / (command_id + ".json")
        no_reparse(path)
        if path.exists():
            if read_json(path, MAX_BODY + 16384) != entry:
                raise AgentError("COMMAND_ID_REUSED")
            return entry
        # Complete a private temporary file before exclusive publication. No overwrite.
        temporary = directory / (".prepare-" + uuid.uuid4().hex + ".tmp")
        try:
            with temporary.open("xb") as stream:
                stream.write(canonical(entry))
                stream.flush()
                os.fsync(stream.fileno())
            try:
                os.link(temporary, path)
            except FileExistsError:
                if read_json(path, MAX_BODY + 16384) != entry:
                    raise AgentError("COMMAND_ID_REUSED") from None
        finally:
            if temporary.exists():
                temporary.unlink()  # Only this call's exact generated temporary file.
        return entry

    def call(self, method, route, *, body=None, params=None, command_id=None):
        self.allow_request(method, route)
        durable = method == "POST" and route != "/search"
        if durable and not command_id:
            raise AgentError("COMMAND_ID_REQUIRED")
        with self.lock:
            started = time.monotonic()
            if durable:
                self.prepare(command_id, method, route, body)
            search = method == 'POST' and route == '/search'
            base, headers = self.authenticate(search=search)
            authenticated = time.monotonic()
            if command_id:
                headers.update({"Idempotency-Key": command_id, "X-Request-Id": "req-" + command_id})
            result = self.send(base, method, route, headers=headers, body=body, params=params)
            if search and isinstance(result.get('retrieval'), dict):
                finished = time.monotonic()
                result['retrieval']['clientTiming'] = {'version': 'agent-client-timing/1', 'unit': 'milliseconds',
                    'authentication': round((authenticated-started)*1000, 3),
                    'searchRoundTrip': round((finished-authenticated)*1000, 3),
                    'total': round((finished-started)*1000, 3)}
            return result

    def recover(self, command_id):
        if not isinstance(command_id, str) or not re.fullmatch(KEY_PATTERN, command_id):
            raise AgentError("INVALID_COMMAND_ID")
        entry = read_json(self.profile.commands / (command_id + ".json"), MAX_BODY + 16384)
        try:
            request = entry["request"]
            if request["binding"] != self.profile.binding:
                raise AgentError("FOREIGN_COMMAND_BINDING")
            expected = self.envelope(command_id, request["method"], request["route"], request["body"])
            if entry != expected or request["method"] != "POST" or request["route"] == "/search":
                raise AgentError("CORRUPT_COMMAND")
        except (KeyError, TypeError):
            raise AgentError("CORRUPT_COMMAND") from None
        return self.call(request["method"], request["route"], body=request["body"], command_id=command_id)

