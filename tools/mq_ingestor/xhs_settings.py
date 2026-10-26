"""Local XHS settings with current-user Windows password protection."""
from __future__ import annotations

import base64
import ctypes
from ctypes import wintypes
import json
import os
from pathlib import Path
import tempfile


MAX_SETTINGS_BYTES = 2 * 1024 * 1024


class SettingsError(ValueError):
    """A settings error that is safe to show without exposing file contents."""


def _dpapi(data: bytes, *, decrypt=False) -> bytes:
    if os.name != "nt":
        raise SettingsError("保存或恢复连接密码需要 Windows 当前用户加密服务")

    class DataBlob(ctypes.Structure):
        _fields_ = [("cbData", wintypes.DWORD),
                    ("pbData", ctypes.POINTER(ctypes.c_ubyte))]

    crypt32 = ctypes.WinDLL("crypt32", use_last_error=True)
    kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
    operation = crypt32.CryptUnprotectData if decrypt else crypt32.CryptProtectData
    operation.argtypes = [ctypes.POINTER(DataBlob), ctypes.c_void_p,
                          ctypes.POINTER(DataBlob), ctypes.c_void_p,
                          ctypes.c_void_p, wintypes.DWORD, ctypes.POINTER(DataBlob)]
    operation.restype = wintypes.BOOL
    kernel32.LocalFree.argtypes = [ctypes.c_void_p]
    kernel32.LocalFree.restype = ctypes.c_void_p
    buffer = ctypes.create_string_buffer(data)
    source = DataBlob(len(data), ctypes.cast(buffer, ctypes.POINTER(ctypes.c_ubyte)))
    result = DataBlob()
    try:
        # CRYPTPROTECT_UI_FORBIDDEN; default scope is the current Windows account.
        if not operation(ctypes.byref(source), None, None, None, None, 1, ctypes.byref(result)):
            raise SettingsError("无法加密或恢复本机密码，请使用原 Windows 账户或重新填写后保存")
        return ctypes.string_at(result.pbData, result.cbData)
    finally:
        if result.pbData:
            kernel32.LocalFree(result.pbData)


def _protect(data: bytes) -> bytes:
    return _dpapi(data)


def _unprotect(data: bytes) -> bytes:
    return _dpapi(data, decrypt=True)


def _passwords(value) -> dict:
    if (not isinstance(value, dict) or set(value) - {"rabbit", "mysql"}
            or any(not isinstance(password, str) for password in value.values())):
        raise SettingsError("本机密码设置格式不正确，请重新填写后保存")
    return {key: value.get(key, "") for key in ("rabbit", "mysql")}


def save_local_settings(path: Path, data: dict, passwords: dict) -> None:
    passwords = _passwords(passwords)
    document = dict(data)
    document.pop("credentials_dpapi", None)
    if any(passwords.values()):
        encoded = json.dumps(passwords, ensure_ascii=False).encode("utf-8")
        document["credentials_dpapi"] = base64.b64encode(_protect(encoded)).decode("ascii")
    content = json.dumps(document, ensure_ascii=False, indent=2).encode("utf-8")
    if len(content) > MAX_SETTINGS_BYTES:
        raise SettingsError("设置文件超过 2 MiB")
    path = Path(path)
    temporary = None
    try:
        path.parent.mkdir(parents=True, exist_ok=True)
        handle, temporary = tempfile.mkstemp(prefix=path.name + ".", suffix=".tmp", dir=path.parent)
        with os.fdopen(handle, "wb") as stream:
            stream.write(content)
            stream.flush()
            os.fsync(stream.fileno())
        os.replace(temporary, path)
        temporary = None
    except OSError:
        raise SettingsError("无法保存本机配置，请检查配置目录的写入权限或磁盘空间") from None
    finally:
        if temporary is not None:
            try:
                Path(temporary).unlink(missing_ok=True)
            except OSError:
                pass


def load_local_settings(path: Path) -> tuple[dict, dict]:
    try:
        with Path(path).open("rb") as stream:
            content = stream.read(MAX_SETTINGS_BYTES + 1)
        if len(content) > MAX_SETTINGS_BYTES:
            raise SettingsError("设置文件超过 2 MiB")
        document = json.loads(content.decode("utf-8-sig"))
        if not isinstance(document, dict):
            raise SettingsError("本机设置格式不正确")
        blob = document.pop("credentials_dpapi", None)
        passwords = {"rabbit": "", "mysql": ""}
        if blob is not None:
            if not isinstance(blob, str):
                raise SettingsError("本机密码设置格式不正确")
            protected = base64.b64decode(blob, validate=True)
            passwords = _passwords(json.loads(_unprotect(protected).decode("utf-8")))
        return document, passwords
    except SettingsError:
        raise
    except OSError:
        raise SettingsError("无法读取本机配置，请检查配置目录的访问权限") from None
    except (ValueError, TypeError, UnicodeError):
        raise SettingsError("本机配置或加密密码已损坏，请重新填写后保存") from None
