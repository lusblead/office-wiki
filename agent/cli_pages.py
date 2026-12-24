"""Noninteractive page operations using the existing workbench transaction protocol."""
import hashlib
import mimetypes
import re

from cli_common import CliError, command_id, identifier, local_file, positive, read_utf8, write_new


def register(subparsers):
    def command(name, help_text, handler, *, page=False, paged=False, version=False):
        p = subparsers.add_parser(name, help=help_text, description=help_text)
        p.set_defaults(handler=handler, operation=name)
        if page:
            p.add_argument("id", type=identifier)
        if paged:
            p.add_argument("--offset", type=int, default=0)
            p.add_argument("--limit", type=positive, default=20)
        if version:
            p.add_argument("--revision", type=positive)
        return p

    command("list", "列出已发布页面", browse, paged=True)
    search = command("search", "搜索标题和正文", browse, paged=True)
    search.add_argument("query")
    search.add_argument("--mode", choices=("hybrid", "lexical"), default="hybrid",
                        help="默认混合检索，语义不可用时回退到关键词；lexical 强制关键词检索")
    search.add_argument("--cursor", help="使用上一页的 cursor 继续混合检索，保持原问题不变")
    command("read", "读取页面和指定版本的正文", browse, page=True, version=True)
    command("history", "列出最近 200 个已发布版本", browse, page=True)
    command("backlinks", "列出指向此页的页面", browse, page=True, paged=True)
    command("context", "读取版本的来源、标签和关联页面", browse, page=True, version=True)
    command("receipt", "用原发布命令标识查收据", browse).add_argument("command_id", type=command_id)
    command("attachments", "列出指定版本的附件", browse, page=True, version=True)
    p = command("download", "下载附件并核验内容哈希", download, page=True)
    p.add_argument("attachment_id", type=identifier)
    p.add_argument("--revision", required=True, type=positive)
    p.add_argument("--out", required=True)

    for name, help_text in (
        ("create", "发布新页面"),
        ("update", "按已读版本更新页面"),
        ("revert", "把历史版本恢复为新版本，保留完整历史"),
        ("attach", "上传附件并发布包含链接的新版本"),
    ):
        p = command(name, help_text, publish, page=name != "create")
        p.add_argument("--command-id", type=command_id, help="用于恢复和核对收据的唯一标识")
        if name != "create":
            p.add_argument("--revision", type=positive, required=True, help="所依据的当前版本")
        if name in ("create", "update"):
            p.add_argument("--title", required=name == "create")
            body = p.add_mutually_exclusive_group()
            body.add_argument("--file", help="UTF-8 Markdown 文件，- 表示标准输入")
            body.add_argument("--body", help="直接提供正文，敏感或多行内容建议使用 --file")
        if name == "update":
            p.add_argument("--allow-unlink", action="store_true",
                           help="允许新版正文移除附件引用，旧版本仍可下载")
        if name == "revert":
            p.add_argument("--to", type=positive, required=True, help="需要还原的历史版本")
        if name == "attach":
            p.add_argument("--file", required=True, help="要上传的文件，最大 32 MiB")


def _page(api, item, revision=None):
    return api.get(f"/pages/{item}", params={} if revision is None else {"revision": revision})


def browse(args, api):
    op = args.operation
    if op == "receipt":
        return api.get(f"/receipts/{args.command_id}")
    if op == "read":
        return _page(api, args.id, args.revision)
    params = {}
    if op in ("list", "search", "backlinks"):
        if not 0 <= args.offset <= 100000 or args.limit > 100:
            raise CliError("INVALID_PAGE_RANGE", "offset 应为 0–100000，limit 应为 1–100。")
        params.update(offset=args.offset, limit=args.limit)
    if op == "list":
        route = "/pages"
    elif op == "search":
        if not args.query.strip():
            raise CliError("EMPTY_QUERY", "请输入关键词。")
        route = "/search"
        params.update(q=args.query, mode=args.mode)
        if args.cursor is not None:
            if not args.cursor.strip() or args.mode != "hybrid" or args.offset:
                raise CliError("USAGE", "游标仅用于混合检索翻页，不能同时指定非零 offset。")
            params["cursor"] = args.cursor
    else:
        suffix = "versions" if op == "history" else op
        route = f"/pages/{args.id}/{suffix}"
        if op in ("context", "attachments") and args.revision is not None:
            params["revision"] = args.revision
    result = api.get(route, params=params)
    # Never dump all page bodies when an agent is only browsing titles or snippets.
    if op in ("list", "history", "search", "backlinks"):
        for item in result["items"]:
            item.pop("body", None)
    return result


def _hash(data):
    return "sha256:" + hashlib.sha256(data).hexdigest()


def download(args, api):
    response = api.binary("GET", f"/pages/{args.id}/attachments/{args.attachment_id}",
                          params={"revision": args.revision}, headers={"Accept": "application/octet-stream"})
    digest = _hash(response.content)
    if digest != response.headers.get("X-Content-SHA256"):
        raise CliError("CONTENT_MISMATCH", "附件校验失败，未写入文件。")
    path = write_new(args.out, response.content)
    return {"path": path, "contentHash": digest, "byteLength": len(response.content)}


def load_input(args):
    # Only --file - reads stdin. An agent may keep its input pipe open indefinitely.
    if args.file is not None:
        args.body = read_utf8(args.file)
        if args.body == "":
            raise CliError("EMPTY_INPUT", "输入为空。清空正文请显式传空字符串给 --body。")
    if args.body is None and (args.operation == "create" or args.title is None):
        raise CliError("BODY_REQUIRED", "请传 --file、--body 或 --file -。")


def _upload(api, before, filename):
    path = local_file(filename)
    if not path.is_file():
        raise CliError("INVALID_ATTACHMENT", "请提供可读取的本地附件文件。")
    limit = 32 * 1024 * 1024
    with path.open("rb") as stream:
        data = stream.read(limit + 1)
    if len(data) > limit:
        raise CliError("ATTACHMENT_TOO_LARGE", "单个附件不能超过 32 MiB。")
    item = before["itemId"]
    staged = api.binary("POST", f"/pages/{item}/uploads", data=data,
                        content_type="application/octet-stream", params={"fileName": path.name},
                        headers={"X-File-Type": mimetypes.guess_type(path.name)[0] or "application/octet-stream"}).json()
    attachment = staged["attachment"]
    if (attachment["itemId"] != item or attachment["contentHash"] != _hash(data)
            or attachment["byteLength"] != len(data)
            or staged["href"] != f"/ui/api/pages/{item}/attachments/{attachment['id']}"):
        raise CliError("UPLOAD_MISMATCH", "暂存的附件与输入文件或页面不符，未发布。")
    label = re.sub(r"([\\\x60*_{}\[\]()<>#+\-.!|])", r"\\\1", attachment["fileName"])
    return staged, before["body"] + f"\n\n[{label}]({staged['href']})\n"


def _commit(api, preview):
    confirmation = {k: preview[k] for k in ("commandId", "previewId", "targetHash")}
    try:
        return api.post("/commits", confirmation)
    except CliError as failure:
        # A failed response is not proof the transaction failed. Only look up the
        # original receipt; never replay the write under another command ID.
        status = failure.details.get("status")
        if isinstance(status, int) and 400 <= status < 500:
            raise
        try:
            return api.get("/receipts/" + preview["commandId"])
        except CliError as lookup:
            if lookup.details.get("status") == 409:
                raise
            raise CliError("COMMIT_OUTCOME_UNKNOWN", "提交结果未确认，请用原命令标识查询收据，勿另发新命令。") from failure


def _publish(args, api, key):
    op = args.operation
    before = None if op == "create" else _page(api, args.id)
    if before and before["revision"] != args.revision:
        raise CliError("REVISION_CONFLICT", "页面已更新，请先读取最新版本并合并修改。",
                       itemId=args.id, expectedRevision=args.revision, currentRevision=before["revision"], status=409)
    staged = None
    reference_page = before
    if op == "revert":
        reference_page = _page(api, args.id, args.to)
        title, body = reference_page["title"], reference_page["body"]
    elif op == "attach":
        staged, body = _upload(api, before, args.file)
        title = before["title"]
    else:
        title = before["title"] if args.title is None else args.title
        body = before["body"] if args.body is None else args.body
    if not title.strip():
        raise CliError("EMPTY_TITLE", "标题不能为空。")

    required = set()
    if reference_page and not (op == "update" and args.allow_unlink):
        prior = api.get(f"/pages/{args.id}/attachments", params={"revision": reference_page["revision"]})
        required.update(a["id"] for a in prior["items"])
    if staged:
        required.add(staged["attachment"]["id"])
    preview = api.post("/previews", {
        "commandId": key, "itemId": before["itemId"] if before else None,
        "expectedHeadEtag": before["headEtag"] if before else None,
        "title": title, "body": body, "uploadIds": [staged["uploadId"]] if staged else [],
    })
    after = preview["after"]
    if (preview["commandId"] != key or preview.get("before") != before
            or (before and preview["itemId"] != before["itemId"])
            or after["title"] != title or after["body"] != body):
        raise CliError("PREVIEW_MISMATCH", "变更预览与输入不一致，未提交。")
    refs = {a["id"] for a in after["attachments"]}
    missing = required - refs
    if missing:
        message = "预览缺少附件引用，未发布。请保留原 Markdown 链接并检查代码块是否已闭合。"
        if op == "update":
            message += "如需移除引用，请显式传 --allow-unlink。"
        raise CliError("ATTACHMENT_REFERENCE_MISSING", message, attachmentIds=sorted(missing))

    receipt = _commit(api, preview)
    if receipt.get("status") != "COMPLETED" or receipt.get("commandId") != key:
        raise CliError("UNCONFIRMED_COMMIT", "尚未取得此命令的完成收据，请查收据。")
    page = receipt["page"]
    exact = _page(api, preview["itemId"], page["revision"])
    if (page != exact or page["itemId"] != preview["itemId"] or page["title"] != title
            or page["body"] != body or (before and page["revision"] <= before["revision"])):
        raise CliError("READBACK_MISMATCH", "提交后的精确版本与预览不符，请检查原命令收据。")
    if refs:
        saved = api.get(f"/pages/{page['itemId']}/attachments", params={"revision": page["revision"]})
        if {a["id"] for a in saved["items"]} != refs:
            raise CliError("READBACK_MISMATCH", "已发布版本的附件与预览不符，请核对原命令收据。")
    if staged:
        receipt["attachment"] = staged["attachment"]
    receipt["verified"] = True
    return receipt


def publish(args, api):
    key = command_id(args.command_id)
    try:
        return _publish(args, api, key)
    except CliError as failure:
        failure.details["commandId"] = key
        if failure.code in ("CONNECTION_LOST", "UNCONFIRMED_COMMIT", "READBACK_MISMATCH", "PENDING"):
            failure.details["receiptCommand"] = f"wiki.cmd receipt {key}"
        raise
