#!/usr/bin/env python3
"""Generate Tachimanga/Mihon repository files for all extensions in this repo.

Outputs in ./public:
  index.min.json  legacy JSON index
  index.json      v2 JSON (human readable)
  index.pb        v2 gzipped protobuf index (what Tachimanga trusts)
  repo.json       points to index.pb and carries the signing fingerprint
  apk/            versioned APKs (plus stable copies for manual links)
  icon/           extension icons
"""
import gzip
import hashlib
import json
import os
import re
import shutil
import subprocess

HITOMI_CODE = int(os.environ.get("EXT_VERSION_CODE", "1"))
HANIME_CODE = int(os.environ.get("HANIME_VERSION_CODE", "1"))
REPO = os.environ.get("REPO", "InkChecker/tachimanga-hitomi-zh")
BASE_URL = os.environ.get(
    "BASE_URL", f"https://raw.githubusercontent.com/{REPO}/repo"
).rstrip("/")
REPO_NAME = "Tachimanga 中文源扩展"
BADGE_LABEL = "EXT"
WEBSITE = f"https://github.com/{REPO}"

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


def build_extensions():
    return [
        {
            "name": "Hitomi.la",
            "pkg": "eu.kanade.tachiyomi.extension.zh.hitomi",
            "lang": "zh",
            "home": "https://hitomi.la",
            "version_id": 1,
            "code": HITOMI_CODE,
            "version_name": f"1.4.{HITOMI_CODE}",
            "apk_source": "hitomi-zh.apk",
            "apk_name": f"hitomi-zh-v{HITOMI_CODE}.apk",
            "icon_source": "src/zh/hitomi/res/mipmap-xhdpi/ic_launcher.png",
            "icon_name": "eu.kanade.tachiyomi.extension.zh.hitomi.png",
            "nsfw": 1,
        },
        {
            "name": "Hanime1.me",
            "pkg": "eu.kanade.tachiyomi.extension.zh.hanimeone",
            "lang": "zh",
            "home": "https://hanimeone.me",
            "version_id": 2,
            "code": HANIME_CODE,
            "version_name": f"1.4.{HANIME_CODE}",
            "apk_source": "hanime1-zh.apk",
            "apk_name": f"hanime1-zh-v{HANIME_CODE}.apk",
            "icon_source": "src/zh/hanime1/res/mipmap-xhdpi/ic_launcher.png",
            "icon_name": "eu.kanade.tachiyomi.extension.zh.hanimeone.png",
            "nsfw": 1,
        },
    ]


def encode_index(fingerprint, extensions):
    ext_list = b""
    for e in extensions:
        sid = source_id(e["name"], e["lang"], e["version_id"])
        resources = pb_str(1, f"{BASE_URL}/apk/{e['apk_name']}")
        resources += pb_str(2, f"{BASE_URL}/icon/{e['icon_name']}")

        entry = (
            pb_str(1, e["name"])
            + pb_str(2, e["pkg"])
            + pb_bytes(3, resources)
            + pb_str(4, "1.6")
            + pb_varint(5, e["code"])
            + pb_str(6, e["version_name"])
            + pb_varint(7, CW_NSFW if e["nsfw"] else CW_SAFE)
            + pb_bytes(
                8,
                pb_varint(1, sid)
                + pb_str(2, e["name"])
                + pb_str(3, e["lang"])
                + pb_str(4, e["home"]),
            )
        )
        ext_list += pb_bytes(1, entry)

    body = pb_str(1, REPO_NAME) + pb_str(2, BADGE_LABEL)
    if fingerprint:
        body += pb_str(3, fingerprint)
    body += pb_bytes(4, pb_str(1, WEBSITE))
    return body + pb_bytes(101, ext_list)


def main():
    fingerprint = signing_fingerprint()
    extensions = build_extensions()
    raw = encode_index(fingerprint, extensions)

    os.makedirs("public/apk", exist_ok=True)
    os.makedirs("public/icon", exist_ok=True)

    legacy = []
    v2_entries = []
    for e in extensions:
        # Versioned APK so the updater never reuses a cached old file.
        shutil.copy(e["apk_source"], f"public/apk/{e['apk_name']}")
        shutil.copy(e["apk_source"], f"public/apk/{e['apk_source']}")
        shutil.copy(e["icon_source"], f"public/icon/{e['icon_name']}")

        sid = source_id(e["name"], e["lang"], e["version_id"])
        legacy.append(
            {
                "name": f"Tachiyomi: {e['name']}",
                "pkg": e["pkg"],
                "apk": e["apk_name"],
                "lang": e["lang"],
                "code": e["code"],
                "version": e["version_name"],
                "nsfw": e["nsfw"],
                "icon": f"icon/{e['icon_name']}",
                "sources": [
                    {
                        "name": e["name"],
                        "lang": e["lang"],
                        "id": str(sid),
                        "baseUrl": e["home"],
                        "versionId": e["version_id"],
                    }
                ],
            }
        )
        v2_entries.append(
            {
                "name": e["name"],
                "packageName": e["pkg"],
                "resources": {
                    "apkUrl": f"{BASE_URL}/apk/{e['apk_name']}",
                    "iconUrl": f"{BASE_URL}/icon/{e['icon_name']}",
                },
                "extensionLib": "1.6",
                "versionCode": str(e["code"]),
                "versionName": e["version_name"],
                "contentWarning": "CONTENT_WARNING_NSFW" if e["nsfw"] else "CONTENT_WARNING_SAFE",
                "sources": [
                    {
                        "id": str(sid),
                        "name": e["name"],
                        "language": e["lang"],
                        "homeUrl": e["home"],
                    }
                ],
            }
        )

    with open("public/index.min.json", "w", encoding="utf-8") as f:
        json.dump(legacy, f, ensure_ascii=False, separators=(",", ":"))

    v2_json = {
        "name": REPO_NAME,
        "badgeLabel": BADGE_LABEL,
        "signingKey": fingerprint,
        "contact": {"website": WEBSITE},
        "extensionList": {"extensions": v2_entries},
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

    for e in extensions:
        print(f"{e['name']}: v{e['version_name']} code={e['code']} apk={e['apk_name']}")
    print(f"fingerprint {fingerprint[:16]}...")


if __name__ == "__main__":
    main()
