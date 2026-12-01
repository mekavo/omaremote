"""Read-only capability policy for the loaded Omarchy workspace implementation.

This module deliberately does not import Lua modules, execute state files, or
assign workspace IDs.  It proves the already-loaded workspace-mode function
and its closed-over state through the compositor REPL, then applies a narrow
selected-bank topology gate. The selected bank may use the verified stock
``dwindle`` or ``scrolling`` layout per workspace; unknown or custom layouts
remain fail-closed.
"""

from __future__ import annotations

import hashlib
import json
from pathlib import Path
import re
from typing import Any


KNOWN_SOURCE_HASHES = {
    "/usr/share/omarchy/default/hypr/workspace-modes.lua":
        "3e0ebdc34f17efc5845f8b549380f7d521f1bf857e3be49d575bf3ea26bdffb4",
    "/usr/share/omarchy/default/hypr/monitor-workspaces.lua":
        "fb5cab7ce9d60bc844e4d6675cf760cc709fc54d4981c1ffea1860e95d132ce0",
}
_MONITOR = re.compile(r"^[A-Za-z0-9_.:-]{1,128}$")
_MODE_KEY = re.compile(r"^[1-9][0-9]{0,9}$")


class WorkspacePolicyError(RuntimeError):
    pass


def _repl(backend: Any, code: str) -> str:
    call = getattr(backend, "call", None)
    if not callable(call):
        raise WorkspacePolicyError("omarchy_workspace_repl_unavailable")
    try:
        value = call("repl", code)
    except Exception as error:
        raise WorkspacePolicyError("omarchy_workspace_repl_unavailable") from error
    if not isinstance(value, str) or len(value) > 32768:
        raise WorkspacePolicyError("omarchy_workspace_repl_invalid")
    return value.strip()


def _json_repl(backend: Any, code: str) -> Any:
    value = _repl(backend, code)
    try:
        return json.loads(value)
    except (TypeError, ValueError) as error:
        raise WorkspacePolicyError("omarchy_workspace_repl_invalid") from error


def _loaded_function(backend: Any) -> tuple[str, int, dict[str, Any]] | None:
    """Return source/line/upvalue summary, or None for a successful API absence."""
    marker = _repl(backend, 'return (function() if type(o) ~= "table" or o.workspaces == nil then return "nil" end; '
                   'return type(o.workspace_mode) == "function" and "function" or "incompatible" end)()')
    if marker == "nil":
        return None
    if marker != "function":
        raise WorkspacePolicyError("omarchy_workspace_api_incompatible")
    raw = _repl(backend, r'''return (function()
        local f = o.workspace_mode
        local i = debug.getinfo(f, "S")
        if not i or type(i.source) ~= "string" or type(i.linedefined) ~= "number" then return nil end
        local result = {source=i.source, line=i.linedefined, names={}, modes_index=0, default_index=0}
        for n=1,32 do
            local name = debug.getupvalue(f, n)
            if not name then break end
            result.names[#result.names+1] = name
            if name == "modes" then result.modes_index=n end
            if name == "default_mode" then result.default_index=n end
        end
        local function quote(s)
            return string.format("%q", s)
        end
        return result.source .. "\30" .. tostring(result.line) .. "\30" ..
            table.concat(result.names, "\31") .. "\30" .. tostring(result.modes_index) .. "\30" .. tostring(result.default_index)
    end)()''')
    value = raw.split("\x1e")
    if len(value) != 5 or not value[0] or not value[1].isdigit() or not value[3].isdigit() or not value[4].isdigit():
        raise WorkspacePolicyError("omarchy_workspace_provenance_invalid")
    names = [name for name in value[2].split("\x1f") if name]
    return value[0], int(value[1]), {"names": names, "modes_index": int(value[3]), "default_index": int(value[4])}


def _upvalue(backend: Any, index: int, expected: str) -> Any:
    if not 1 <= index <= 32:
        raise WorkspacePolicyError("omarchy_workspace_upvalue_missing")
    # Serialize only scalar mode data; no user Lua is evaluated.
    raw = _repl(backend, f'''return (function()
        local name, value = debug.getupvalue(o.workspace_mode, {index})
        if name ~= {json.dumps(expected)} then return nil end
        if {json.dumps(expected)} == "default_mode" then return "D:" .. tostring(value or "") end
        if type(value) ~= "table" then return nil end
        local result = {{}}
        for key, mode in pairs(value) do
            if type(key) ~= "string" or type(mode) ~= "string" then return nil end
            result[#result+1] = key .. "=" .. mode
        end
        table.sort(result)
        return "M:" .. table.concat(result, string.char(31))
    end)()''')
    prefix = "D:" if expected == "default_mode" else "M:"
    if not raw.startswith(prefix):
        raise WorkspacePolicyError("omarchy_workspace_upvalue_invalid")
    raw = raw[len(prefix):]
    if expected == "default_mode":
        return raw
    result = {}
    for item in raw.split("\x1f") if raw else []:
        if "=" not in item:
            raise WorkspacePolicyError("omarchy_workspace_upvalue_invalid")
        key, mode = item.split("=", 1)
        result[key] = mode
    return result


def _source_trusted(source: str) -> str:
    if source.startswith("@"):
        source = source[1:]
    expected = KNOWN_SOURCE_HASHES.get(source)
    if expected is None:
        raise WorkspacePolicyError("omarchy_workspace_source_untrusted")
    try:
        data = Path(source).read_bytes()
    except OSError as error:
        raise WorkspacePolicyError("omarchy_workspace_source_unavailable") from error
    if hashlib.sha256(data).hexdigest() != expected:
        raise WorkspacePolicyError("omarchy_workspace_source_changed")
    return source


def _topology(backend: Any) -> tuple[list[dict[str, Any]], dict[str, Any]]:
    try:
        # ManagedDisplay's legacy snapshot intentionally drops tiledLayout;
        # use the compositor's explicit raw evidence for this capability gate.
        spaces = json.loads(backend.call("-j", "workspaces"))
        active = json.loads(backend.call("-j", "activeworkspace"))
        default = json.loads(backend.call("-j", "getoption", "general:layout"))
        if not isinstance(default, dict) or default.get("str") not in ("dwindle", "scrolling"):
            raise WorkspacePolicyError("omarchy_workspace_mode_unsupported")
    except Exception as error:
        raise WorkspacePolicyError("omarchy_workspace_topology_unavailable") from error
    if (not isinstance(spaces, list) or not 1 <= len(spaces) <= 128 or
            not isinstance(active, dict) or type(active.get("id")) is not int or active["id"] <= 0):
        raise WorkspacePolicyError("omarchy_workspace_topology_invalid")
    result = []
    for item in spaces:
        if (not isinstance(item, dict) or type(item.get("id")) is not int or item["id"] == 0 or
                not -2147483648 <= item["id"] <= 2147483647 or
                not isinstance(item.get("name"), str) or not isinstance(item.get("monitor"), str) or
                not _MONITOR.fullmatch(item["monitor"]) or type(item.get("windows")) is not int or
                not 0 <= item["windows"] <= 10000):
            raise WorkspacePolicyError("omarchy_workspace_topology_invalid")
        if item["id"] > 0 and item.get("tiledLayout") not in ("dwindle", "scrolling"):
            raise WorkspacePolicyError("omarchy_workspace_topology_invalid")
        result.append(dict(item))
    if len({item["id"] for item in result}) != len(result):
        raise WorkspacePolicyError("omarchy_workspace_topology_invalid")
    if not isinstance(active.get("monitor"), str) or not _MONITOR.fullmatch(active["monitor"]):
        raise WorkspacePolicyError("omarchy_workspace_active_invalid")
    monitor = active["monitor"]
    block = (active["id"] - 1) // 10
    lower, upper = block * 10 + 1, block * 10 + 10
    owned = [item for item in result if lower <= item["id"] <= upper and item["monitor"] == monitor]
    if any(item["id"] > 0 and item["monitor"] == monitor and not lower <= item["id"] <= upper
           for item in result):
        raise WorkspacePolicyError("omarchy_workspace_foreign_bank")
    return owned, {"monitor": monitor, "block": block, "lower": lower, "upper": upper}


def _bank_provenance(backend):
    raw = _repl(backend, r'''return (function()
        if type(o.workspaces) ~= "table" or o.workspaces.slots ~= 10 then return nil end
        if o.workspaces ~= package.loaded["default.hypr.monitor-workspaces"] then return nil end
        local result = {}
        for _, name in ipairs({"workspace_id", "focus", "move_to_monitor"}) do
            local f = o.workspaces[name]
            if type(f) ~= "function" then return nil end
            local info = debug.getinfo(f, "S")
            if not info or type(info.source) ~= "string" then return nil end
            result[#result+1] = name .. "=" .. info.source
        end
        return table.concat(result, string.char(31))
    end)()''')
    parts = raw.split("\x1f")
    expected = ("workspace_id", "focus", "move_to_monitor")
    if len(parts) != len(expected):
        raise WorkspacePolicyError("omarchy_workspace_api_incompatible")
    sources = []
    for name, part in zip(expected, parts):
        if not part.startswith(name + "="):
            raise WorkspacePolicyError("omarchy_workspace_api_incompatible")
        source = _source_trusted(part[len(name) + 1:])
        if not source.endswith("/monitor-workspaces.lua"):
            raise WorkspacePolicyError("omarchy_workspace_api_incompatible")
        sources.append(source)
    return sources


def snapshot(backend: Any, verified_env: dict[str, Any] | None = None) -> dict[str, Any]:
    """Return read-only provenance and topology evidence for a policy decision."""
    function = _loaded_function(backend)
    if function is None:
        raise WorkspacePolicyError("omarchy_workspace_api_missing")
    source, line, upvalues = function
    _source_trusted(source)
    bank_sources = _bank_provenance(backend)
    if upvalues["modes_index"] == 0 or upvalues["default_index"] == 0:
        raise WorkspacePolicyError("omarchy_workspace_upvalue_missing")
    modes = _upvalue(backend, upvalues["modes_index"], "modes")
    default = _upvalue(backend, upvalues["default_index"], "default_mode")
    if not isinstance(modes, dict) or default not in ("", "dwindle", "scrolling"):
        raise WorkspacePolicyError("omarchy_workspace_mode_unsupported")
    for key, mode in modes.items():
        if not _MODE_KEY.fullmatch(key) or not isinstance(mode, str):
            raise WorkspacePolicyError("omarchy_workspace_mode_unsupported")
    owned, bank = _topology(backend)
    selected = {str(item["id"]) for item in owned}
    if any(key in selected and mode not in ("dwindle", "scrolling")
           for key, mode in modes.items()):
        raise WorkspacePolicyError("omarchy_workspace_mode_unsupported")
    if verified_env and verified_env.get("compositor_source") not in (None, source):
        raise WorkspacePolicyError("omarchy_workspace_source_mismatch")
    return {"source": source, "line": line, "modes": dict(modes), "default_mode": default,
            "bank_sources": bank_sources,
            "owned": owned, "bank": bank}


def classify(backend: Any, verified_env: dict[str, Any] | None = None) -> tuple[str, str | None]:
    """Return ``legacy``, ``unsupported`` or ``supported`` plus a fixed reason."""
    try:
        function = _loaded_function(backend)
    except WorkspacePolicyError as error:
        return "unsupported", str(error)
    if function is None:
        return "legacy", "omarchy_workspace_api_missing"
    try:
        snapshot(backend, verified_env)
    except WorkspacePolicyError as error:
        return "unsupported", str(error)
    return "supported", None
