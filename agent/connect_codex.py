"""Opt-in Codex stdio configuration for the Windows Office Wiki distribution."""
import ctypes
import json
import os
from pathlib import Path
import stat
import sys
import tempfile
import tomllib


SERVER = "office_wiki"
BEGIN = "# >>> Office Wiki (managed v1) >>>"
END = "# <<< Office Wiki (managed v1) <<<"
AGENT = Path(__file__).resolve().with_name("office_agent.py")
EXE = str(Path(sys.executable).resolve())


class ConfigError(Exception):
    pass


def read_config(path):
    try:
        info = path.lstat()
    except FileNotFoundError:
        return None
    if (not stat.S_ISREG(info.st_mode) or info.st_nlink != 1
            or info.st_file_attributes & stat.FILE_ATTRIBUTE_REPARSE_POINT):
        raise ConfigError("CODEX_CONFIG_IO")
    return path.read_bytes()


def publish(path, original, content):
    # Python 3.13 limits a Windows temporary directory to the user and admins.
    # Keep it on this volume. No config, key, or backup goes to the app folder.
    path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=path.parent, prefix=".office-wiki-") as scratch:
        new = Path(scratch) / "config.toml"
        with new.open("xb") as out:
            out.write(content)
            out.flush()
            os.fsync(out.fileno())
        if read_config(path) != original:
            raise ConfigError("CODEX_CONFIG_CHANGED")
        if original is None:
            new.rename(path)  # Windows refuses a concurrently created destination.
        else:
            # Unlike os.replace, ReplaceFileW preserves the original file's DACL.
            replace = ctypes.WinDLL("kernel32", use_last_error=True).ReplaceFileW
            replace.argtypes = [ctypes.c_wchar_p] * 3 + [ctypes.c_uint32, ctypes.c_void_p, ctypes.c_void_p]
            replace.restype = ctypes.c_int
            if not replace(str(path), str(new), None, 0, None, None):
                raise ctypes.WinError(ctypes.get_last_error())


def entry(executable, agent):
    return {"command": executable, "args": ["-B", "-X", "utf8", agent, "serve"]}


def section(settings, nl):
    # Include exactly one leading separator so disconnection restores original bytes.
    return nl.join(["", BEGIN, "[mcp_servers.office_wiki]",
                    *(f"{key} = {json.dumps(value, ensure_ascii=False)}" for key, value in settings.items()),
                    END, ""])


def without_managed(text, nl):
    table = tomllib.loads(text).get("mcp_servers", {})
    if not isinstance(table, dict):
        raise ConfigError("CODEX_CONFIG_CONFLICT")
    if SERVER not in table and BEGIN not in text and END not in text:
        return text, False
    old = table.get(SERVER)
    if isinstance(old, dict) and isinstance(old.get("args"), list) and len(old["args"]) == 5:
        command, script = old.get("command"), old["args"][3]
        if (isinstance(command, str) and isinstance(script, str)
                and old == entry(command, script) and Path(script).name == AGENT.name
                and text.count(BEGIN) == text.count(END) == 1):
            block = section(old, nl)
            if block in text:
                stripped = text.replace(block, "", 1)
                if SERVER not in tomllib.loads(stripped).get("mcp_servers", {}):
                    return stripped, old == entry(EXE, str(AGENT))
    # Never overwrite a hand-edited block, a duplicate marker or a same-name server.
    raise ConfigError("CODEX_CONFIG_CONFLICT")


def configure(action):
    home = Path(os.environ.get("CODEX_HOME") or Path.home() / ".codex")
    if not home.is_absolute():
        raise ConfigError("CODEX_CONFIG_IO")
    path = home / "config.toml"
    original = read_config(path)
    text = (original or b"").decode("utf-8-sig")
    nl = "\r\n" if "\r\n" in text else "\n"
    base, connected = without_managed(text, nl)
    if action == "status":
        return "CONNECTED" if connected and AGENT.is_file() else "DISCONNECTED"
    if action == "connect":
        if not AGENT.is_file():
            raise ConfigError("OFFICE_AGENT_MISSING")
        base += section(entry(EXE, str(AGENT)), nl)
    if text != base:
        tomllib.loads(base)
        encoding = "utf-8-sig" if (original or b"").startswith(b"\xef\xbb\xbf") else "utf-8"
        publish(path, original, base.encode(encoding))
    return "CONNECTED" if action == "connect" else "DISCONNECTED"


if __name__ == "__main__":
    try:
        if len(sys.argv) != 2 or sys.argv[1] not in {"connect", "disconnect", "status"}:
            raise ConfigError("INVALID_CONFIG_ACTION")
        print(configure(sys.argv[1]))
    except ConfigError as exc:
        print(exc)
        sys.exit(1)
    except (ValueError, RecursionError):
        print("CODEX_CONFIG_INVALID")
        sys.exit(1)
    except OSError:
        print("CODEX_CONFIG_IO")
        sys.exit(1)
