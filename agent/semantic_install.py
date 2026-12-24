"""Explicit, pinned, offline-capable installation of the local CPU encoder."""
from contextlib import contextmanager
from hashlib import file_digest, sha256
import json
import os
from pathlib import Path
import shutil
import stat
import uuid

from cli_common import CliError, local_file
from wiki_agent.client import AgentError, no_reparse
from wiki_agent.windows import assert_private


def _lock():
    return json.loads(Path(__file__).with_name("semantic-lock.json").read_bytes())


def _tree(path, root):
    with os.scandir(path) as entries:
        for entry in entries:
            child = Path(entry.path)
            attributes = child.stat(follow_symlinks=False)
            if attributes.st_file_attributes & stat.FILE_ATTRIBUTE_REPARSE_POINT:
                raise ValueError("Unexpected redirection")
            assert_private(child)
            if entry.is_dir(follow_symlinks=False):
                yield from _tree(child, root)
            elif stat.S_ISREG(attributes.st_mode) and attributes.st_nlink == 1:
                with child.open("rb") as f:
                    yield child.relative_to(root).as_posix(), file_digest(f, "sha256").hexdigest()
            else:
                raise ValueError("Unexpected component entry")


def verify_component(path):
    """Verify the exact expanded tree before adding deps to sys.path. No downloads."""
    try:
        root = Path(path).absolute()
        no_reparse(root)
        if not root.exists():
            raise CliError("MODEL_MISSING", "尚未安装本地语义组件。")
        assert_private(root)
        lock = _lock()
        tree = sha256()
        for name, digest in sorted(_tree(root, root)):
            tree.update(f"{digest}  {name}\n".encode("utf8"))
        if tree.hexdigest() != lock["treeSha256"]:
            raise ValueError("Unexpected component digest")
        return lock
    except (OSError, ValueError, KeyError, AgentError) as exc:
        raise CliError("MODEL_INVALID", "本地语义组件损坏或权限不安全。") from exc


def _result(lock, target, status):
    return {"status": status, "path": str(target), "component": lock["component"],
            "treeSha256": lock["treeSha256"], "bytes": sum(item["bytes"] for item in lock["files"])}


def installed():
    from office_agent import root_path
    target = root_path() / "semantic" / _lock()["component"]
    return _result(verify_component(target), target, "ALREADY_INSTALLED")


def _copy_verified(stream, dest, item):
    """Check both size and digest before an archive may be unpacked."""
    remain = item["bytes"]
    digest = sha256()
    with dest.open("xb") as f:
        while remain:
            part = stream.read(min(remain, 1024 * 1024))
            if not part:
                break
            f.write(part)
            digest.update(part)
            remain -= len(part)
        if remain or stream.read(1) or digest.hexdigest() != item["sha256"]:
            raise CliError("MODEL_INVALID", "组件文件长度或 SHA-256 不符。", file=item["name"])


def _download(item, dest):
    from urllib.error import URLError
    from urllib.request import HTTPRedirectHandler, build_opener
    from http.client import HTTPException

    class HttpsOnly(HTTPRedirectHandler):
        def redirect_request(self, req, fp, code, msg, headers, newurl):
            if not newurl.startswith("https://"):
                raise CliError("DOWNLOAD_FAILED", "拒绝不安全的下载重定向。", file=item["name"])
            return super().redirect_request(req, fp, code, msg, headers, newurl)

    if not item["url"].startswith(("https://huggingface.co/", "https://files.pythonhosted.org/")):
        raise CliError("MODEL_INVALID", "未知组件下载来源。")
    try:
        with build_opener(HttpsOnly()).open(item["url"], timeout=40) as response:
            _copy_verified(response, dest, item)
    except (URLError, HTTPException, TimeoutError, ConnectionError):
        raise CliError("DOWNLOAD_FAILED", "无法下载本地推理组件，可使用已校验的离线组件目录。",
                       file=item["name"]) from None


def _collect(lock, dest, source=None):
    for item in lock["files"]:
        filename = item["name"]
        if Path(filename).name != filename or os.path.isreserved(filename):
            raise CliError("MODEL_INVALID", "组件锁包含无效文件名。")
        if source is None:
            _download(item, dest / filename)
        else:
            src = local_file(source / filename)
            if not src.is_file():
                raise CliError("MODEL_MISSING", "离线目录缺少已锁定的文件。", file=filename)
            with src.open("rb") as data:
                _copy_verified(data, dest / filename, item)


def _publish_download(lock, folder):
    from tempfile import TemporaryDirectory
    if folder.exists() and (not folder.is_dir() or any(folder.iterdir())):
        expected = {item["name"] for item in lock["files"]}
        if not folder.is_dir() or {p.name for p in folder.iterdir()} != expected:
            raise CliError("OUTPUT_EXISTS", "目标已有其他内容，请指定空目录。")
        for item in lock["files"]:
            f = local_file(folder / item["name"])
            if f.is_file() and f.stat().st_size == item["bytes"]:
                with f.open("rb") as src:
                    if file_digest(src, "sha256").hexdigest() == item["sha256"]:
                        continue
            raise CliError("OUTPUT_EXISTS", "目标已有其他内容，请指定空目录。")
        return _result(lock, folder, "DOWNLOADED")

    folder.parent.mkdir(parents=True, exist_ok=True)
    with TemporaryDirectory(dir=folder.parent, prefix=".office-download-") as tmp:
        staging = Path(tmp) / "files"
        staging.mkdir()
        _collect(lock, staging)
        if folder.exists():
            # Retain a caller-provided empty directory and its ACL. Windows
            # refuses to overwrite files created concurrently at the destination.
            no_reparse(folder)
            for part in staging.iterdir():
                part.rename(folder / part.name)
        else:
            staging.rename(folder)
    return _result(lock, folder, "DOWNLOADED")


@contextmanager
def private_scratch(parent):
    from office_agent import private
    # On Windows Python 3.13 TemporaryDirectory uses mode 0700 and grants
    # Administrators access. Inherit the Wiki parent ACL (owner and SYSTEM) instead.
    tmp = parent / (".bge-" + uuid.uuid4().hex[:16])
    tmp.mkdir()
    try:
        private(tmp)
        yield tmp
    finally:
        shutil.rmtree(tmp)


def install(source=None, download_to=None):
    """Called by the CLI under the lifecycle lock; never called by a query."""
    import zipfile
    from office_agent import office_root, private
    lock = _lock()
    if download_to is not None:
        if source is not None:
            raise CliError("USAGE", "离线安装和预下载不能同时执行。")
        return _publish_download(lock, local_file(download_to))

    parent = office_root() / "semantic"
    no_reparse(parent)
    parent.mkdir(exist_ok=True)
    private(parent)
    target = parent / lock["component"]
    no_reparse(target)
    if target.exists():
        private(target)
        try:
            return installed()
        except CliError as exc:
            if exc.code != "MODEL_INVALID":
                raise

    source = local_file(source) if source is not None else None
    with private_scratch(parent) as scratch:
        staged = scratch / "new"
        staged.mkdir()
        _collect(lock, scratch, source)
        for item in lock["files"]:
            f = scratch / item["name"]
            if f.suffix == ".whl":
                # Wheel hashes are pinned, including paths and vendor notices. No
                # setup script, dependency resolver or pip environment is invoked.
                with zipfile.ZipFile(f) as wheel:
                    wheel.extractall(staged / "deps")
            else:
                f.rename(staged / f.name)
        verify_component(staged)
        # Retain unknown/corrupt contents for inspection, outside the trusted path.
        old = parent / (".invalid-" + uuid.uuid4().hex[:16])
        if target.exists():
            target.rename(old)
        try:
            staged.rename(target)
        except OSError:
            if old.exists():
                old.rename(target)
            raise
    result = _result(lock, target, "INSTALLED")
    if old.exists():
        result["quarantined"] = str(old)
    return result
