#!/usr/bin/env python3
"""Generate Tachimanga/Mihon repository files.

Outputs in ./public:
  index.min.json  legacy JSON index
  index.json      v2 JSON (human readable)
  index.pb        v2 gzipped protobuf index (what Tachimanga trusts)
  repo.json       points to index.pb and carries the signing fingerprint
  apk/            versioned APK (plus a stable copy for manual links)
  icon/           extension icon
"""
import gzip
import hashlib
import json
import os
import re
import shutil
import subprocess

CODE = int(os.environ.get("EXT_VERSION_CODE", "1"))
REPO = os.environ.get("REPO", "InkChecker/tachimanga-hitomi-zh")
BASE_URL = os.environ.get(
    "BASE_URL", f"https://raw.githubusercontent.com/{REPO}/repo"
).rstrip("/")
REPO_NAME = "Hitomi 中文源"
BADGE_LABEL = "HITOMI"
WEBSITE = f"https://github.com/{REPO}"

PKG = "eu.kanade.tachiyomi.extension.zh.hitomi"
NAME = "Hitomi.la"
LANG = "zh"
HOME = "https://hitomi.la"
VERSION_ID = 1
VERSION_NAME = f"1.4.{CODE}"
APK_NAME = f"hitomi-zh-v{CODE}.apk"
ICON_NAME = f"{PKG}.png"
FINGERPRINT_FALLBACK = (
    "95443372ef8e853b134e4575e68d91800eccaed5941dbce8bb804e66e1979407"
)

CW_SAFE, CW_NSFW = 1, 3


def source_id(name, lang, version_id=1):
    digest = hashlib.md5(f"{name.lower()}/{lang}/{version_id}".encode()).digest()
    value = 0
    for byte in digest[:8]:
        value = (value << 8) | byte
    return value & 0x7FFFFFFFFFFFFFFF


def signing_fingerprint():
    env = os.environ.get("SIGNING_KEY_FINGERPRINT")
    if env:
        return env.replace(":", "").lower()
    keystore = os.path.join("signing", "repo.keystore")
    password = os.environ.get("KEYSTORE_PASSWORD", "")
    if os.path.exists(keystore) and password:
        try:
            out = subprocess.run(
                ["keytool", "-list", "-v", "-keystore", keystore, "-storepass", password],
                capture_output=True,
                text=True,
            ).stdout
            match = re.search(r"SHA256:\s*([0-9A-Fa-f:]+)", out)
            if match:
                return match.group(1).replace(":", "").lower()
        except Exception:
            pass
    return FINGERPRINT_FALLBACK


def _varint(value):
    out = bytearray()
    while True:
        byte = value & 0x7F
        value >>= 7
        out.append(byte | (0x80 if value else 0))
        if not value:
            return bytes(out)


def _tag(field, wire):
    return _varint((field << 3) | wire)


def pb_varint(field, value):
    return _tag(field, 0) + _varint(value)


def pb_bytes(field, value):
    return _tag(field, 2) + _varint(len(value)) + value


def pb_str(field, value):
    return pb_bytes(field, value.encode("utf-8"))


def encode_index(fingerprint):
    sid = source_id(NAME, LANG, VERSION_ID)
    resources = pb_str(1, f"{BASE_URL}/apk/{APK_NAME}")
    resources += pb_str(2, f"{BASE_URL}/icon/{ICON_NAME}")

    entry = (
        pb_str(1, NAME)
        + pb_str(2, PKG)
        + pb_bytes(3, resources)
        + pb_str(4, "1.6")
        + pb_varint(5, CODE)
        + pb_str(6, VERSION_NAME)
        + pb_varint(7, CW_NSFW)
        + pb_bytes(
            8,
            pb_varint(1, sid)
            + pb_str(2, NAME)
            + pb_str(3, LANG)
            + pb_str(4, HOME),
        )
    )

    body = pb_str(1, REPO_NAME) + pb_str(2, BADGE_LABEL)
    if fingerprint:
        body += pb_str(3, fingerprint)
    body += pb_bytes(4, pb_str(1, WEBSITE))
    return body + pb_bytes(101, pb_bytes(1, entry)), sid


def main():
    fingerprint = signing_fingerprint()
    raw, sid = encode_index(fingerprint)

    os.makedirs("public/apk", exist_ok=True)
    os.makedirs("public/icon", exist_ok=True)

    # Versioned APK so the updater never reuses a cached old file.
    shutil.copy("hitomi-zh.apk", f"public/apk/{APK_NAME}")
    shutil.copy("hitomi-zh.apk", "public/apk/hitomi-zh.apk")
    shutil.copy(
        "src/zh/hitomi/res/mipmap-xhdpi/ic_launcher.png",
        f"public/icon/{ICON_NAME}",
    )

    legacy = [
        {
            "name": f"Tachiyomi: {NAME}",
            "pkg": PKG,
            "apk": APK_NAME,
            "lang": LANG,
            "code": CODE,
            "version": VERSION_NAME,
            "nsfw": 1,
            "icon": f"icon/{ICON_NAME}",
            "sources": [
                {
                    "name": NAME,
                    "lang": LANG,
                    "id": str(sid),
                    "baseUrl": HOME,
                    "versionId": VERSION_ID,
                }
            ],
        }
    ]
    with open("public/index.min.json", "w", encoding="utf-8") as f:
        json.dump(legacy, f, ensure_ascii=False, separators=(",", ":"))

    v2_json = {
        "name": REPO_NAME,
        "badgeLabel": BADGE_LABEL,
        "signingKey": fingerprint,
        "contact": {"website": WEBSITE},
        "extensionList": {
            "extensions": [
                {
                    "name": NAME,
                    "packageName": PKG,
                    "resources": {
                        "apkUrl": f"{BASE_URL}/apk/{APK_NAME}",
                        "iconUrl": f"{BASE_URL}/icon/{ICON_NAME}",
                    },
                    "extensionLib": "1.6",
                    "versionCode": str(CODE),
                    "versionName": VERSION_NAME,
                    "contentWarning": "CONTENT_WARNING_NSFW",
                    "sources": [
                        {
                            "id": str(sid),
                            "name": NAME,
                            "language": LANG,
                            "homeUrl": HOME,
                        }
                    ],
                }
            ]
        },
    }
    with open("public/index.json", "w", encoding="utf-8") as f:
        json.dump(v2_json, f, indent=2, ensure_ascii=False)

    with open("public/index.pb", "wb") as f:
        f.write(gzip.compress(raw, mtime=0))

    with open("public/repo.json", "w", encoding="utf-8") as f:
        json.dump(
            {
                "index_v2": f"{BASE_URL}/index.pb",
                "meta": {
                    "name": REPO_NAME,
                    "website": WEBSITE,
                    "signingKeyFingerprint": fingerprint,
                },
            },
            f,
            indent=2,
            ensure_ascii=False,
        )

    print(f"v{CODE}: {APK_NAME}, source id {sid}, fingerprint {fingerprint[:16]}...")


if __name__ == "__main__":
    main()
