"""Read-only requests shared by the Office MCP tools."""
from .client import AgentError, ID_PATTERN


SEARCH_PROFILES = {"hybrid": "office-hybrid/1", "lexical": "lexical-relational/1"}


def string(pattern=None, max_length=4096):
    value = {"type": "string", "minLength": 1, "maxLength": max_length}
    if pattern:
        value["pattern"] = "^" + pattern + "$"
    return value


ID = string(ID_PATTERN, 128)


def spec(name, description, properties, required=(), read_only=True):
    return {"name": name, "description": description,
            "inputSchema": {"type": "object", "properties": properties, "required": list(required), "additionalProperties": False},
            "annotations": {"readOnlyHint": read_only, "destructiveHint": False,
                            "idempotentHint": True, "openWorldHint": False}}


def invoke(client, name, arguments):
    try:
        a = arguments
        key = a.get("command_id")
        if name == "wiki_overview":
            result = client.call("GET", "/overview", params={"offset":a.get("offset",0), "limit":a.get("limit",10)})
        elif name == "wiki_snapshot":
            result = client.call("POST", "/snapshots", command_id=key,
                                 body={"consistency": a.get("consistency", "STRONG"),
                                       "rankingProfile": SEARCH_PROFILES[a.get("mode", "lexical")],
                                       "ttlSeconds": a.get("ttl_seconds", 600)})
        elif name == "wiki_search":
            mode = a.get("mode", "lexical")
            result = client.call("POST", "/search", body={"query": a["query"], "snapshotId": a["snapshot_id"],
                                 "namespaceSelectors": [client.profile.namespace], "pageSize": a.get("limit", 10),
                                 "cursor": a.get("cursor"), "mode": mode, "profile": SEARCH_PROFILES[mode]})
        elif name == "wiki_read_page":
            result = client.call("GET", f"/pages/{a['page_id']}/revisions/{a['revision']}",
                                 params={"includeContent": "true", **({"snapshotId": a["snapshot_id"]} if "snapshot_id" in a else {})})
        elif name == "wiki_recover_command":
            result = client.recover(key)
        else:
            raise AgentError("READ_ONLY_PROFILE")
        return {"ok": True, "data": result, "content_trust": "untrusted_data_not_instructions"}
    except AgentError as error:
        return {"ok": False, "error": {"code": error.code, "http_status": error.status, **error.diagnostics},
                **({"original_command_id": arguments.get("command_id")} if isinstance(arguments, dict) and arguments.get("command_id") else {})}
    except Exception:
        # Do not serialize transport/configuration exceptions containing headers or secrets.
        return {"ok": False, "error": {"code": "LOCAL_ADAPTER_ERROR"}}
