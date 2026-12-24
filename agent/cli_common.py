"""Shared argument and file contracts for the Office Wiki CLI."""
import argparse
import os
from pathlib import Path
import re
import sys
import uuid

from wiki_agent.client import ID_PATTERN, MAX_BODY, no_reparse


class CliError(Exception):
    def __init__(self, code, message, **details):
        super().__init__(message)
        self.code = code
        self.details = details


def positive(value):
    n = int(value)
    if not 1 <= n <= 2**63 - 1:
        raise argparse.ArgumentTypeError("请输入正整数。")
    return n


def identifier(value):
    if not re.fullmatch(ID_PATTERN, value):
        raise argparse.ArgumentTypeError("页面或附件 ID 无效。")
    return value


def command_id(value=None):
    if value is None:
        return "cli-" + uuid.uuid4().hex
    if not re.fullmatch(r"[A-Za-z0-9_-]{8,80}", value):
        raise CliError("INVALID_COMMAND_ID", "命令 ID 需为 8 到 80 位字母、数字、下划线或连字符。")
    return value


def local_file(path):
    dest = Path(os.path.abspath(path))
    if dest.drive.startswith("\\\\") or os.path.isreserved(dest):
        raise CliError("INVALID_PATH", "请使用普通本地文件路径。")
    no_reparse(dest)
    return dest


def read_utf8(path):
    if str(path) == "-":
        if sys.stdin is None or sys.stdin.isatty():
            raise CliError("INPUT_REQUIRED", "请通过管道提供 UTF-8 正文，或传入文件路径。")
        raw = sys.stdin.buffer.read(MAX_BODY + 1)
    else:
        src = local_file(path)
        if not src.is_file():
            raise CliError("FILE_ERROR", "请提供可读的本地文件。")
        with src.open("rb") as f:
            raw = f.read(MAX_BODY + 1)
    if len(raw) > MAX_BODY:
        raise CliError("INPUT_TOO_LARGE", "单页输入不能超过 1 MiB。")
    try:
        return raw.decode("utf-8-sig")
    except UnicodeDecodeError:
        raise CliError("INVALID_UTF8", "输入文件或管道须使用 UTF-8 编码。") from None


def write_new(path, data):
    dest = local_file(path)
    # Stage beside the destination. On Windows rename fails if another writer won.
    temp = dest.with_name(".office-export-" + uuid.uuid4().hex + ".tmp")
    try:
        with temp.open("xb") as f:
            f.write(data)
            f.flush()
            os.fsync(f.fileno())
        temp.rename(dest)
    except FileExistsError:
        raise CliError("OUTPUT_EXISTS", "输出文件已存在，请换用新路径。") from None
    finally:
        temp.unlink(missing_ok=True)
    return str(dest)
