#!/usr/bin/env python3
"""Validate a standalone APK for ordinary installation; never uses adb's -t bypass."""
from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import struct
import subprocess
import zipfile


def manifest_identity(badging: str, manifest: str, package: str, abi: str) -> dict:
    identity = re.search(r"package: name='([^']+)' versionCode='(\d+)' versionName='([^']+)'", badging)
    if identity is None or identity[1] != package:
        raise ValueError("APK 包名与预期不符")
    for attribute in ("testOnly", "isSplitRequired"):
        value = re.search(rf"android:{attribute}\b[^\n]*", manifest)
        if value and re.search(r"=true\b|0xffffffff\b|\b0x1\b", value[0], re.I):
            raise ValueError(f"APK 的 {attribute} 为 true，普通安装器不能独立安装")
    if re.search(r"\bsplit='[^']+'", badging):
        raise ValueError("这是拆分 APK，不能作为独立安装包交付")
    native = re.search(r"^native-code:\s*(.+)$", badging, re.M)
    abis = re.findall(r"'([^']+)'", native[1]) if native else []
    if abis != [abi]:
        raise ValueError(f"APK 架构与预期不符：{abis}")
    return {"application_id": identity[1], "version_code": int(identity[2]), "version_name": identity[3], "abis": abis}


def check_native_files(apk: Path, abi: str) -> None:
    machine = {"arm64-v8a": 183, "x86_64": 62}[abi]
    required = {f"lib/{abi}/{name}" for name in ("librime_jni.so", "libonnxruntime.so", "libc++_shared.so")}
    with zipfile.ZipFile(apk) as archive:
        damaged = archive.testzip()
        if damaged:
            raise ValueError(f"APK 文件损坏：{damaged}")
        if not required.issubset(archive.namelist()):
            raise ValueError("APK 缺少输入法或模型运行库")
        for name in archive.namelist():
            if not name.startswith("lib/") or not name.endswith(".so"):
                continue
            with archive.open(name) as stream:
                header = stream.read(20)
            if name.split("/")[1] != abi or len(header) != 20 or header[:6] != b"\x7fELF\x02\x01" or struct.unpack_from("<H", header, 18)[0] != machine:
                raise ValueError(f"原生库架构有误：{name}")


def run(command: list[str]) -> str:
    result = subprocess.run(command, capture_output=True, text=True, encoding="utf-8", errors="replace")
    if result.returncode:
        raise RuntimeError((result.stdout + result.stderr).strip())
    return result.stdout + result.stderr


def verify(apk: Path, sdk: Path, package: str, abi: str) -> dict:
    candidates = [path for path in (sdk / "build-tools").iterdir() if (path / "aapt2.exe").is_file()]
    tools = max(candidates, key=lambda path: tuple(int(n) for n in re.findall(r"\d+", path.name)))
    aapt = str(tools / "aapt2.exe")
    identity = manifest_identity(run([aapt, "dump", "badging", str(apk)]),
        run([aapt, "dump", "xmltree", str(apk), "--file", "AndroidManifest.xml"]), package, abi)
    signer = run([str(tools / "apksigner.bat"), "verify", "--verbose", "--print-certs", str(apk)])
    if not re.search(r"Verified using v2 scheme[^\n]*:\s*true", signer):
        raise ValueError("APK 未通过 v2 签名校验")
    check_native_files(apk, abi)
    digest = hashlib.sha256()
    with apk.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(block)
    certificate = re.search(r"certificate SHA-256 digest:\s*([a-f0-9]+)", signer)
    return identity | {"size": apk.stat().st_size, "sha256": digest.hexdigest(),
        "certificate_sha256": certificate[1] if certificate else "", "ordinary_install_manifest": True}


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    parser.add_argument("--sdk", type=Path, default=os.environ.get("ANDROID_SDK_ROOT") or os.environ.get("ANDROID_HOME"))
    parser.add_argument("--package", required=True)
    parser.add_argument("--abi", choices=("arm64-v8a", "x86_64"), required=True)
    parser.add_argument("--receipt", type=Path)
    args = parser.parse_args()
    if args.sdk is None:
        parser.error("请通过 --sdk 或 ANDROID_SDK_ROOT 指定 Android SDK")
    result = verify(args.apk.resolve(), args.sdk, args.package, args.abi)
    text = json.dumps(result, ensure_ascii=False, indent=2)
    if args.receipt:
        args.receipt.parent.mkdir(parents=True, exist_ok=True)
        args.receipt.write_text(text + "\n", encoding="utf-8")
    print(text)


if __name__ == "__main__":
    main()
