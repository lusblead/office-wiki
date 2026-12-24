"""Single-batch, session-bound transfer of local documents and portable Wiki archives."""
import hashlib
import io
import json
import os
from pathlib import Path
import stat
import zipfile

from cli_common import CliError, command_id, identifier, positive, read_utf8, write_new
from wiki_agent.client import no_reparse

MIB = 1024 * 1024
APP = Path(__file__).resolve().parents[1]


def register(subparsers):
    parser = subparsers.add_parser("import", help="导入一个 ZIP，或一批 Markdown 文件和目录（最多 100 页）")
    parser.add_argument("paths", nargs="+", metavar="PATH", help="递归读取指定目录内的 .md，不跟随链接")
    parser.add_argument("--dry-run", action="store_true", help="只返回预检结果，不发布")
    parser.add_argument("--skip-conflicts", action="store_true", help="跳过同名页，默认整批不发布")
    parser.add_argument("--command-id", type=command_id, help="自定导入命令标识，丢失响应后可查收据")
    parser.set_defaults(handler=import_pages, operation="import")

    parser = subparsers.add_parser("import-receipt", help="核对原始导入命令的持久收据")
    parser.add_argument("command_id", metavar="COMMAND_ID", type=command_id)
    parser.set_defaults(handler=import_receipt, operation="import-receipt")

    parser = subparsers.add_parser("export", help="导出单页 .md 原文，或含附件的 .zip 内容包")
    parser.add_argument("ids", metavar="ID", nargs="+", type=identifier)
    parser.add_argument("--out", required=True, metavar="FILE", help="新的 .md 或 .zip 文件，不覆盖")
    parser.add_argument("--revision", type=positive, metavar="N", help="单页指定版本，默认固定当前版本")
    parser.set_defaults(handler=export_pages, operation="export")

    subparsers.add_parser("backup", help="创建并验证当前 Windows 身份的完整备份").set_defaults(handler=backup, operation="backup")
    subparsers.add_parser("backups", help="列出本机备份及恢复说明").set_defaults(handler=backups, operation="backups")


def _visible(path):
    if path.name.startswith(".") or path.name.lower() in ("node_modules", "__pycache__") or path == APP:
        return False
    attrs = path.lstat().st_file_attributes
    return not attrs & (stat.FILE_ATTRIBUTE_HIDDEN | stat.FILE_ATTRIBUTE_SYSTEM | stat.FILE_ATTRIBUTE_REPARSE_POINT)


def _markdown(folder):
    # Propagate directory errors. Importing a silently incomplete batch can break internal links.
    for entry in sorted(folder.iterdir(), key=lambda p: p.name.casefold()):
        if not _visible(entry):
            continue
        if entry.is_dir():
            yield from _markdown(entry)
        elif entry.suffix.lower() == ".md" and entry.is_file():
            yield entry


def _source_archive(paths):
    if any(not p.strip() for p in paths):
        raise CliError("INVALID_SOURCE", "请明确指定要导入的文件或目录，不能使用空路径。")
    roots = [Path(os.path.abspath(p)) for p in paths]
    files = []
    for path in roots:
        if path.drive.startswith("\\\\") or path == path.parent:
            raise CliError("INVALID_SOURCE", "请指定本地文件或具体目录，不能导入网络路径或整个磁盘。")
        no_reparse(path)
        if not _visible(path) or any(part.lower() in (".git", ".hg", ".svn", "node_modules") for part in path.parts):
            raise CliError("INVALID_SOURCE", "不能导入程序根目录、隐藏或系统路径。", path=str(path))
        if path.is_file() and path.suffix.lower() == ".zip" and len(roots) == 1:
            with path.open("rb") as stream:
                data = stream.read(52 * MIB + 1)
            if len(data) > 52 * MIB:
                raise CliError("IMPORT_TOO_LARGE", "ZIP 文件超过 52 MiB。")
            return data
        if path.is_dir():
            entries = _markdown(path)
        elif path.is_file() and path.suffix.lower() == ".md":
            entries = [path]
        else:
            raise CliError("INVALID_SOURCE", "请单独导入一个 ZIP，或指定 Markdown 文件和目录。")
        for entry in entries:
            if len(files) == 100:
                raise CliError("IMPORT_TOO_LARGE", "每批最多 100 页，请按关联关系分批。")
            files.append(entry)
    if not files or len(set(files)) != len(files):
        raise CliError("INVALID_SOURCE", "未找到 Markdown 文件，或同一文件被选择了多次。")
    if len({file.drive.lower() for file in files}) > 1:
        raise CliError("INVALID_SOURCE", "请按磁盘分批导入，以保留相对链接。")

    # Both preflight methods use PortableArchive.plain. An in-memory ZIP carries
    # relative paths and fits the full 50 MiB batch without the 1 MiB JSON cap.
    base = Path(os.path.commonpath([file.parent for file in files]))
    buffer = io.BytesIO()
    with zipfile.ZipFile(buffer, "w") as bundle:
        total = 0
        for file in files:
            data = read_utf8(str(file)).encode("utf-8")
            total += len(data)
            if total > 50 * MIB:
                raise CliError("IMPORT_TOO_LARGE", "批次正文超过 50 MiB，请按关联关系分批。")
            bundle.writestr(zipfile.ZipInfo(file.relative_to(base).as_posix()), data)
    return buffer.getvalue()


def _summary(receipt, key):
    if receipt["commandId"] != key or receipt["status"] != "COMPLETED":
        raise CliError("IMPORT_UNVERIFIED", "无法核对原导入收据，请用 import-receipt 检查。", commandId=key)
    return {**receipt, "pageCount": len(receipt["pages"]),
            "pages": [{k: p[k] for k in ("itemId", "title", "revision", "contentHash")} for p in receipt["pages"]]}


def import_receipt(args, api):
    key = args.command_id
    return _summary(api.get("/imports/receipts/" + key), key)


def _commit(api, preview):
    key = preview["commandId"]
    confirmation = {k: preview[k] for k in ("commandId", "previewId", "targetHash")}
    try:
        receipt = api.post("/imports/commits", confirmation)
    except CliError as failure:
        status = failure.details.get("status")
        if isinstance(status, int) and 400 <= status < 500:
            raise
        # A lost response must never cause a second import. Read only the original receipt.
        try:
            receipt = api.get("/imports/receipts/" + key)
        except CliError:
            raise CliError("IMPORT_OUTCOME_UNKNOWN", "导入结果未确认，请用 import-receipt 核对，勿换命令重试。",
                           commandId=key) from failure
    summary = _summary(receipt, key)
    if (summary["skippedCount"] != len(preview["skippedPaths"]) or
            summary["pageCount"] != preview["pageCount"] or
            any(saved["revision"] != 1 or any(saved[k] != planned[k] for k in ("itemId", "title", "body"))
                for saved, planned in zip(receipt["pages"], preview["pages"], strict=True))):
        raise CliError("IMPORT_UNVERIFIED", "收据与预检不一致，请核对原命令。", commandId=key)
    return summary


def import_pages(args, api):
    key = args.command_id or command_id()
    try:
        preview = api.binary("POST", "/imports/preflight/zip", data=_source_archive(args.paths),
                             content_type="application/zip",
                             params={"commandId": key, "skipConflicts": args.skip_conflicts}).json()
        report = {k: preview[k] for k in ("commandId", "canCommit", "pageCount", "attachmentCount",
                                          "totalBytes", "warnings", "conflicts", "skippedPaths")}
        if preview["commandId"] != key:
            raise CliError("IMPORT_UNVERIFIED", "预检命令标识不符。")
        if args.dry_run or not preview["canCommit"]:
            api.post(f"/imports/previews/{preview['previewId']}/cancel", {})
            if args.dry_run:
                return {**report, "status": "PREVIEW",
                        "pages": [{"path": p["path"], "title": p["title"]} for p in preview["pages"]]}
            if args.skip_conflicts and not preview["pageCount"] and preview["skippedPaths"]:
                return {**report, "status": "SKIPPED", "skippedCount": len(preview["skippedPaths"]), "pages": []}
            raise CliError("IMPORT_CONFLICT", "同名冲突，整批未发布。可用 --skip-conflicts 跳过冲突页。", **report)
        return {**report, **_commit(api, preview)}
    except CliError as error:
        error.details["commandId"] = key
        raise


def export_pages(args, api):
    output = Path(args.out)
    md = output.suffix.lower() == ".md"
    if not md and output.suffix.lower() != ".zip":
        raise CliError("INVALID_OUTPUT", "导出文件必须使用 .md 或 .zip 后缀。")
    if len(args.ids) > 100 or len(set(args.ids)) != len(args.ids):
        raise CliError("INVALID_SELECTION", "请选择不重复的页面，每批最多 100 页。")
    if len(args.ids) != 1 and (md or args.revision is not None):
        raise CliError("INVALID_SELECTION", "指定版本和 Markdown 导出仅支持单页，多页请导出 ZIP。")
    selections = [{"itemId": item, "revision": args.revision or api.get("/pages/" + item)["revision"]}
                  for item in args.ids]
    warnings = []
    if md:
        response = api.binary("GET", f"/pages/{args.ids[0]}/export", params={"revision": selections[0]["revision"]},
                              headers={"Accept": "text/markdown, application/json"})
    else:
        response = api.binary("POST", "/exports", data=json.dumps({"pages": selections}).encode("utf-8"),
                              content_type="application/json", headers={"Accept": "application/zip"})
    digest = "sha256:" + hashlib.sha256(response.content).hexdigest()
    expected = "text/markdown" if md else "application/zip"
    if response.headers.get("Content-Type", "").split(";")[0].strip().lower() != expected:
        raise CliError("EXPORT_INVALID", "服务返回的导出类型不匹配。")
    if not md:
        if response.headers.get("X-Content-SHA256") != digest:
            raise CliError("EXPORT_INVALID", "导出包校验失败。")
        with zipfile.ZipFile(io.BytesIO(response.content)) as bundle:
            manifest = json.loads(bundle.read("manifest.json"))
        if [{"itemId": p["itemId"], "revision": p["revision"]} for p in manifest["pages"]] != selections:
            raise CliError("EXPORT_INVALID", "导出包与所选版本不匹配。")
        warnings = manifest["warnings"]
    dest = write_new(str(output), response.content)
    return {"path": dest, "pages": selections, "byteLength": len(response.content),
            "contentHash": digest, "warnings": warnings}


def backup(args, api):
    receipt = api.post("/backups", {})
    if receipt["status"] != "VERIFIED":
        raise CliError("BACKUP_UNVERIFIED", "备份尚未通过服务端验证。", backupId=receipt["backupId"])
    return receipt


def backups(args, api):
    return api.get("/backups")
