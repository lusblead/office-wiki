"""Office Wiki local owner CLI. All successful operations emit one JSON result."""
import argparse
from contextlib import closing
import json
import sys

import cli_pages
import cli_transfer
from cli_common import CliError
from cli_runtime import discover, ensure_running, lifecycle_lock, restore, stop, workbench
from connect_codex import ConfigError, configure
from office_agent import VERSION, OfficeClient, enroll, root_path
from wiki_agent.client import AgentError, Profile


class Parser(argparse.ArgumentParser):
    def error(self, message):
        raise CliError("USAGE", message, help=self.prog + " --help")


def parser():
    p = Parser(prog="wiki.cmd", description="本地办公 Wiki。默认输出一行 UTF-8 JSON，无弹窗。", allow_abbrev=False)
    p.add_argument("--version", action="version", version=VERSION)
    sub = p.add_subparsers(dest="operation", required=True, metavar="COMMAND")
    init = sub.add_parser("init", help="建库或复用已有办公库，验证可读写")
    init.add_argument("--codex", action="store_true", help="同时注册只读身份并配置当前用户的 Codex")
    sub.add_parser("start", help="无窗口启动或复用服务")
    sub.add_parser("status", help="检查服务状态，不创建或启动")
    sub.add_parser("stop", help="正常关闭无窗口实例，重复执行安全")
    sub.add_parser("restart", help="正常停止并重启无窗口实例")
    sub.add_parser("doctor", help="验证工作台访问和已配置的只读身份")
    overview = sub.add_parser("overview", help="分页浏览目录、标签和摘要")
    overview.add_argument("--offset", type=int, default=0)
    overview.add_argument("--limit", type=int, default=20)
    codex = sub.add_parser("codex", help="接入、检查或移除 Codex 只读配置")
    codex.add_argument("action", choices=["connect", "disconnect", "status", "verify"])
    cli_pages.register(sub)
    cli_transfer.register(sub)
    sub.add_parser("restore", help="先做安全备份，再恢复本机备份").add_argument("backup_id")
    for child in sub.choices.values():
        child.allow_abbrev = False
    return p


def codex_config(action):
    try:
        return configure(action) == "CONNECTED"
    except ConfigError as error:
        raise CliError(str(error), "请核对 Codex 同名配置、权限或程序路径，不会覆盖自定义条目。") from None
    except (ValueError, RecursionError):
        raise CliError("CODEX_CONFIG_INVALID", "Codex 配置不是有效的 UTF-8 TOML。") from None


def check_reader(root, endpoint):
    profile_path = root / "profiles/personal-readonly.json"
    if not profile_path.is_file():
        raise CliError("NOT_ENROLLED", "运行 wiki.cmd codex connect 配置本地只读身份。")
    with closing(OfficeClient(Profile.load(profile_path), endpoint["pid"])) as reader:
        result = reader.call("GET", "/overview", params={"offset": 0, "limit": 1})
    return {"readOnlyVerified": True, "total": result["total"]}


def connect(root, endpoint):
    codex_config("status")  # Reject a malformed or conflicting config before enrollment.
    enroll(root, endpoint["pid"], root / "profiles/personal-readonly.json")
    verified = check_reader(root, endpoint)
    return {"configured": codex_config("connect"), **verified}


def describe(root, endpoint):
    return {"initialized": (root / "data/shared-wiki.db").is_file(), "running": bool(endpoint),
            "root": str(root), "pid": endpoint["pid"] if endpoint else None}


def execute(args):
    root = root_path()
    op = args.operation
    if op == "status":
        return describe(root, discover(root))
    if op == "stop":
        return stop(root)
    if op == "restore":
        return restore(root, args.backup_id)
    if op == "codex" and args.action in ("disconnect", "status"):
        return {"configured": codex_config(args.action)}
    if op == "codex" and args.action == "verify" and not codex_config("status"):
        raise CliError("NOT_CONNECTED", "请先运行 wiki.cmd codex connect。", configured=False)
    if op == "restart":
        stop(root)
    endpoint = ensure_running(root, existing_only=op == "doctor" or (op == "codex" and args.action == "verify"))
    if op == "codex":
        if args.action == "connect":
            return connect(root, endpoint)
        return {"configured": True, **check_reader(root, endpoint)}
    with workbench(root, endpoint) as api:
        if op in ("init", "start", "restart", "doctor"):
            view = api.get("/session")
            total = api.get("/overview", params={"limit": 1})["total"]
            result = {**describe(root, endpoint), "headless": api.headless, "writeEnabled": view["writeEnabled"], "total": total}
            if op == "init" and args.codex:
                result["codex"] = connect(root, endpoint)
            elif op == "doctor":
                result["codex"] = {"configured": codex_config("status")}
                if result["codex"]["configured"]:
                    result["codex"].update(check_reader(root, endpoint))
            return result
        if op == "overview":
            if not 0 <= args.offset <= 100000 or not 1 <= args.limit <= 100:
                raise CliError("INVALID_PAGE_RANGE", "offset 应为 0–100000，limit 应为 1–100。")
            return api.get("/overview", params={"offset": args.offset, "limit": args.limit})
        return args.handler(args, api)


def main():
    try:
        argv = sys.argv[1:]
        if not argv or argv[0] == "help":
            argv = [*argv[1:], "--help"]
        args = parser().parse_args(argv)
        if args.operation in ("create", "update"):
            cli_pages.load_input(args)
        with lifecycle_lock():
            data = execute(args)
        output = {"ok": True, "data": data}
        status = 0
    except CliError as e:
        status = 2 if e.code in ("USAGE", "INVALID_COMMAND_ID") else 1
        output = {"ok": False, "error": {"code": e.code, "message": str(e), **e.details}}
    except AgentError as e:
        hints = {"GUI_INSTANCE_RUNNING": "桌面实例正在运行，未停止其进程。",
                 "CREDENTIAL_UNAVAILABLE": "请检查创建办公库的 Windows 账户和本机凭据。",
                 "OFFICE_WIKI_NOT_RUNNING": "服务未运行，请执行 wiki.cmd start。",
                 "NOT_FOUND": "请确认运行中的实例已更新到当前版本。"}
        output = {"ok": False, "error": {"code": e.code, "status": e.status,
                  "message": hints.get(e.code, "办公库访问失败，请检查当前实例、权限和凭据。")}}
        status = 1
    except OSError as e:
        output = {"ok": False, "error": {"code": "FILE_ERROR", "winerror": getattr(e, "winerror", None),
                  "message": "本地文件、用户目录或运行环境不可用，请检查路径和权限。"}}
        status = 1
    except Exception as e:
        # Never serialize the request, session, credential, or a raw transport exception.
        output = {"ok": False, "error": {"code": "LOCAL_ERROR", "type": type(e).__name__,
                  "message": "命令未能完成，请核对程序版本和本机权限。"}}
        status = 1
    print(json.dumps(output, ensure_ascii=False, separators=(",", ":")))
    return status


if __name__ == "__main__":
    sys.exit(main())
