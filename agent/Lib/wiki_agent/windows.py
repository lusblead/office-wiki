"""Reuse pywin32 for exact, owner-scoped Windows credential and ACL operations."""

import hashlib
from pathlib import Path


def current_sid():
    import win32api
    import win32con
    import win32security

    token = win32security.OpenProcessToken(win32api.GetCurrentProcess(), win32con.TOKEN_QUERY)
    try:
        return win32security.GetTokenInformation(token, win32security.TokenUser)[0]
    finally:
        token.Close()


def sid_hash():
    import win32security

    return hashlib.sha256(win32security.ConvertSidToStringSid(current_sid()).encode("utf-8")).hexdigest()


def assert_private(path: Path):
    import win32security

    allowed = {win32security.ConvertSidToStringSid(current_sid()), "S-1-5-18"}
    security = win32security.GetFileSecurity(
        str(path), win32security.OWNER_SECURITY_INFORMATION | win32security.DACL_SECURITY_INFORMATION
    )
    if win32security.ConvertSidToStringSid(security.GetSecurityDescriptorOwner()) not in allowed:
        raise ValueError("PRIVATE_PATH_REQUIRED")
    acl = security.GetSecurityDescriptorDacl()
    if acl is None:
        raise ValueError("PRIVATE_PATH_REQUIRED")
    for index in range(acl.GetAceCount()):
        ace = acl.GetAce(index)
        if ace[0][0] != win32security.ACCESS_ALLOWED_ACE_TYPE or win32security.ConvertSidToStringSid(ace[2]) not in allowed:
            raise ValueError("PRIVATE_PATH_REQUIRED")


def read_credential(prefix: str, app: str, credential: str) -> str:
    import win32cred

    # Exact single target, same SID hash and UTF-8 bytes as WindowsCredentialStore.
    target = f"{prefix}{sid_hash()}/{app}/{credential}"
    value = win32cred.CredRead(target, win32cred.CRED_TYPE_GENERIC, 0)["CredentialBlob"]
    return bytes(value).decode("utf-8", errors="strict")
