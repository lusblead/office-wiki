"""Local service lifecycle. No browser, clipboard, persistent session or shell command."""
from contextlib import ExitStack, closing, contextmanager
import ctypes
from ctypes import wintypes
from pathlib import Path
import re
import subprocess
import sys
import time

import httpx
import win32api
import win32con

from cli_common import CliError
from office_agent import ADMIN_APP, ADMIN_ID, PREFIX, OfficeClient, authenticate_owner, private
from wiki_agent import windows
from wiki_agent.client import AgentError, Profile, canonical, no_reparse

APP = Path(__file__).resolve().parents[1]
JAVA = APP / "runtime/bin/java.exe"
JAR = APP / "app/office.jar"
kernel = ctypes.WinDLL("kernel32", use_last_error=True)
kernel.CreateMutexW.argtypes = [wintypes.LPVOID, wintypes.BOOL, wintypes.LPCWSTR]
kernel.CreateMutexW.restype = wintypes.HANDLE
kernel.WaitForSingleObject.argtypes = [wintypes.HANDLE, wintypes.DWORD]
kernel.WaitForSingleObject.restype = wintypes.DWORD
kernel.ReleaseMutex.argtypes = [wintypes.HANDLE]
kernel.CloseHandle.argtypes = [wintypes.HANDLE]
kernel.QueryFullProcessImageNameW.argtypes = [wintypes.HANDLE, wintypes.DWORD, wintypes.LPWSTR,
                                              ctypes.POINTER(wintypes.DWORD)]


@contextmanager
def lifecycle_lock():
    # Hold through CLI writes so that restore cannot race a just-published change.
    name = "Local\\OfficeWiki-CLI-" + windows.sid_hash()
    handle = kernel.CreateMutexW(None, False, name)
    if not handle:
        raise ctypes.WinError(ctypes.get_last_error())
    try:
        if kernel.WaitForSingleObject(handle, 120_000) not in (0, 0x80):
            raise CliError("CLI_BUSY", "上一个命令还未结束，请稍后重试。")
        try:
            yield
        finally:
            kernel.ReleaseMutex(handle)
    finally:
        kernel.CloseHandle(handle)


def owner(root):
    return OfficeClient(Profile(root, ADMIN_APP, ADMIN_ID, PREFIX, purpose="administration"))


def process_handle(pid):
    handle = win32api.OpenProcess(win32con.SYNCHRONIZE | 0x1000, False, pid)
    length = wintypes.DWORD(32768)
    path = ctypes.create_unicode_buffer(length.value)
    if (not kernel.QueryFullProcessImageNameW(int(handle), 0, path, ctypes.byref(length))
            or Path(path.value) not in (JAVA, APP / "OfficeWiki.exe")):
        handle.Close()
        raise CliError("OTHER_INSTALLATION", "检测到其他目录的实例，请在原目录用 wiki.cmd stop 停止它。")
    return handle


def discover(root):
    endpoint = root / "runtime/endpoint.json"
    no_reparse(endpoint)
    if not endpoint.is_file():
        return None
    private(root)
    try:
        with closing(owner(root)) as client:
            current = client.discover()
        process_handle(current["pid"]).Close()
        return current
    except AgentError as error:
        if error.code == "OFFICE_WIKI_NOT_RUNNING":
            return None
        raise


def launch(root, restore=None):
    # Use the embedded VM directly. The GUI bootstrapper forks a second process,
    # so its PID cannot prove which service activated a backup.
    args = [str(JAVA), "-Djava.net.preferIPv4Stack=true", "-Dfile.encoding=UTF-8",
            "-Xmx384m", "-XX:TieredStopAtLevel=1", "-jar", str(JAR), "--headless"]
    if restore:
        args.extend(["--restore", restore])
    if not JAVA.is_file() or not JAR.is_file():
        raise CliError("MISSING_RUNTIME", "请完整解压 Office Wiki，保留所有目录。")
    process = subprocess.Popen(args, cwd=APP, shell=False, close_fds=True,
                               creationflags=subprocess.CREATE_NO_WINDOW,
                               stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    deadline = time.monotonic() + (180 if restore else 45)
    while time.monotonic() < deadline:
        endpoint = discover(root)
        if endpoint:
            if restore and endpoint["pid"] != process.pid:
                raise CliError("RESTORE_UNCONFIRMED", "其他实例抢先启动，请核实备份恢复结果。")
            return endpoint
        status = process.poll()
        if status is not None:
            raise CliError("RESTORE_REJECTED" if restore else "START_FAILED",
                           "启动失败，请核对程序完整性、当前用户目录与 Windows 凭据。" if not restore else
                           "备份无法激活，请检查完整性、账户、凭据和数据库关闭状态。", exitCode=status)
        time.sleep(.12)
    raise CliError("START_TIMEOUT", "等待启动超时，请先运行 status 核实实例状态。", pid=process.pid)


def ensure_running(root, *, existing_only=False):
    with lifecycle_lock():
        if existing_only and not (root / "data/shared-wiki.db").is_file():
            raise CliError("NOT_INITIALIZED", "请先运行 wiki.cmd init。")
        return discover(root) or launch(root)


def admin_action(client, endpoint, action):
    auth = authenticate_owner(client, endpoint)
    reply = client.send(endpoint["baseUrl"], "POST", "/admin/" + action,
                        headers={**auth, "Content-Type": "application/json"},
                        body={"instanceId": endpoint["instanceId"]})
    if reply.get("instanceId") != endpoint["instanceId"]:
        raise CliError("INSTANCE_MISMATCH", "运行实例已改变，请重新检查状态。")
    return reply


def stop(root):
    current = discover(root)
    if not current:
        return {"running": False, "stopped": False}
    with closing(owner(root)) as client:
        handle = process_handle(current["pid"])
        try:
            stopped = admin_action(client, current, "stop")
            if stopped.get("status") != "STOPPING" or kernel.WaitForSingleObject(int(handle), 45_000) != 0:
                raise CliError("STOP_TIMEOUT", "未确认旧进程已退出，请先检查状态。")
        finally:
            handle.Close()
    if discover(root):
        raise CliError("INSTANCE_CHANGED", "停止期间有另一实例启动，请重新检查状态。")
    return {"running": False, "stopped": True}


class Workbench:
    """An in-memory session for one owner command. Never expose its headers to callers."""
    def __init__(self, client, endpoint, session):
        self.client = client
        self.base = endpoint["baseUrl"]
        self.headless = session["headless"]
        self.headers = {"Origin": self.base, "X-CSRF-Token": session["csrfToken"],
                        "Cookie": "OFFICE_WIKI_HUMAN=" + session["sessionId"]}

    def binary(self, method, route, data=None, content_type=None, params=None, headers=None):
        h = {**self.headers, **(headers or {})}
        if content_type:
            h["Content-Type"] = content_type
        try:
            response = self.client.request(method, self.base + "/ui/api" + route,
                                           content=data, params=params, headers=h, timeout=120)
        except httpx.HTTPError:
            raise CliError("CONNECTION_LOST", "无法确认请求结果，写入操作请按原命令 ID 查询收据。") from None
        status = response.status_code
        if status == 202:
            raise CliError("PENDING", "操作尚未完成，请用原命令 ID 查收据。", status=status)
        if not 200 <= status < 300:
            try:
                problem = response.json()
            except ValueError:
                problem = {}
            code = problem.get("code") if isinstance(problem, dict) else None
            if not isinstance(code, str) or not re.fullmatch(r"[A-Z][A-Z0-9_]{1,79}", code):
                code = {404:"NOT_FOUND",409:"CONFLICT",413:"TOO_LARGE",422:"INVALID_INPUT"}.get(status, "HTTP_ERROR")
            message = problem.get("message") if isinstance(problem, dict) else None
            raise CliError(code, message[:320] if isinstance(message, str) else f"服务返回 HTTP {status}。", status=status)
        return response

    def get(self, route, params=None):
        return self.binary("GET", route, params=params).json()

    def post(self, route, body):
        return self.binary("POST", route, data=canonical(body), content_type="application/json").json()


@contextmanager
def workbench(root, endpoint):
    with closing(owner(root)) as client:
        session = admin_action(client, endpoint, "cli-session")
        api = Workbench(client.http, endpoint, session)
        try:
            yield api
        finally:
            try:
                api.post("/session/logout", {})
            except (CliError, ValueError):
                # A failed logout must not invite a duplicate write. Server expiry remains active.
                print("临时会话未能主动注销，将在服务端超时失效。", file=sys.stderr)


@contextmanager
def query_session(root):
    # Serialize startup and authorization, but never hold the lifecycle mutex
    # while a query waits for inference or a caller waits for the index.
    with ExitStack() as stack:
        with lifecycle_lock():
            api = stack.enter_context(workbench(root, ensure_running(root)))
        yield api


def install_component(root, source):
    from semantic_install import install, installed, private_scratch

    # A fresh root must be created and restricted by the bundled Java service.
    if not root.is_dir():
        ensure_running(root)
    private(root)
    try:
        return installed()
    except CliError as error:
        if error.code not in ("MODEL_MISSING", "MODEL_INVALID"):
            raise

    # Slow network I/O should not block a functioning keyword service.
    with ExitStack() as files:
        if source is None:
            source = files.enter_context(private_scratch(root)) / "offline"
            install(download_to=source)
        with lifecycle_lock():
            previous = stop(root)  # A GUI instance must not be killed.
            try:
                return install(source=source)
            finally:
                if previous["stopped"]:
                    ensure_running(root)


def restore(root, backup_id):
    if not re.fullmatch(r"human-[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}", backup_id):
        raise CliError("INVALID_BACKUP_ID", "请传入 backups 返回的完整 backupId。")
    target = root / "data/backups" / backup_id / "manifest.properties"
    no_reparse(target)
    if not target.is_file():
        raise CliError("BACKUP_NOT_FOUND", "当前办公库没有此备份。")
    with workbench(root, ensure_running(root, existing_only=True)) as api:
        if not api.headless:
            raise CliError("GUI_INSTANCE_RUNNING", "桌面版正在运行，未中断其会话。")
        safety = api.post("/backups", {})
        if safety.get("status") != "VERIFIED":
            raise CliError("BACKUP_UNVERIFIED", "恢复前备份未核验，不切换现有数据。")
    undo = safety["backupId"]
    stop(root)
    try:
        restored = launch(root, restore=backup_id)
        with workbench(root, restored) as api:
            count = api.get("/overview", params={"limit": 1})["total"]
    except CliError as error:
        error.details["safetyBackupId"] = undo
        if error.code == "RESTORE_REJECTED" and not (root / "data/.restore-journal.properties").exists():
            # Restore validation failed before activation or the service rolled back.
            try:
                ensure_running(root, existing_only=True)
                error.details["running"] = True
            except (AgentError, CliError, OSError):
                error.details["running"] = False
        raise
    return {"restored": backup_id, "safetyBackupId": undo, "total": count, "running": True}
