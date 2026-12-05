#!/usr/bin/env python3
"""检查发布 APK 是否携带本机源码/用户目录；这不代替秘密扫描或人工隐私审阅。"""
import argparse
import re
import zipfile
from pathlib import Path

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("apk", type=Path)
args = parser.parse_args()
root = Path(__file__).resolve().parents[1]
markers = {str(root).encode(), str(Path.home()).encode(), b"/Users/", b"/home/", b"C:\\Users\\"}
patterns = [re.compile(re.escape(marker), re.IGNORECASE) for marker in markers if len(marker) > 3]
# 同时覆盖原生字符串、DEX UTF-8 和可能存在的 UTF-16 路径。
patterns += [re.compile(re.escape(marker.decode().encode("utf-16-le")), re.IGNORECASE) for marker in markers if len(marker) > 3]
failures = []
try:
    with zipfile.ZipFile(args.apk) as archive:
        if archive.testzip() is not None:
            raise SystemExit("APK ZIP integrity check failed")
        for entry in archive.infolist():
            if entry.is_dir():
                continue
            data = archive.read(entry)
            if any(pattern.search(data) for pattern in patterns):
                failures.append(entry.filename)
except (OSError, zipfile.BadZipFile):
    raise SystemExit("Could not read APK or invalid ZIP archive") from None
if failures:
    # 不输出命中的具体路径或其上下文，以免日志再次泄露私人目录。
    raise SystemExit("Private build-path markers found in APK entries: " + ", ".join(failures))
print("APK build-path privacy check passed: " + args.apk.name)
