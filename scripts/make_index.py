#!/usr/bin/env python3
import hashlib
import json
import os
import shutil

CODE = int(os.environ.get("EXT_VERSION_CODE", "1"))
REPO = os.environ.get("REPO", "")
PKG = "eu.kanade.tachiyomi.extension.zh.hitomi"
NAME = "Hitomi.la"
LANG = "zh"
VERSION_ID = 1
FINGERPRINT = "95443372ef8e853b134e4575e68d91800eccaed5941dbce8bb804e66e1979407"

# Same id generation as Tachiyomi/Mihon: md5("$name/$lang/$versionId")[:16], sign bit cleared.
raw = hashlib.md5(f"{NAME.lower()}/{LANG}/{VERSION_ID}".encode()).hexdigest()[:16]
source_id = int(raw, 16) & 0x7FFFFFFFFFFFFFFF

os.makedirs("public/apk", exist_ok=True)
os.makedirs("public/icon", exist_ok=True)
shutil.copy("hitomi-zh.apk", "public/apk/hitomi-zh.apk")
shutil.copy(
    "src/zh/hitomi/res/mipmap-xhdpi/ic_launcher.png",
    f"public/icon/{PKG}.png",
)

entry = [
    {
        "name": f"Tachiyomi: {NAME}",
        "pkg": PKG,
        "apk": "hitomi-zh.apk",
        "lang": LANG,
        "code": CODE,
        "version": f"1.4.{CODE}",
        "nsfw": 1,
        "icon": f"icon/{PKG}.png",
        "sources": [
            {
                "name": NAME,
                "lang": LANG,
                "id": str(source_id),
                "baseUrl": "https://hitomi.la",
                "versionId": VERSION_ID,
            }
        ],
    }
]

with open("public/index.min.json", "w", encoding="utf-8") as f:
    json.dump(entry, f, ensure_ascii=False, separators=(",", ":"))

with open("public/index.json", "w", encoding="utf-8") as f:
    json.dump(entry, f, ensure_ascii=False, indent=2)

repo = {
    "meta": {
        "name": "Hitomi 中文源",
        "website": f"https://github.com/{REPO}" if REPO else "",
        "signingKeyFingerprint": FINGERPRINT,
    }
}
with open("public/repo.json", "w", encoding="utf-8") as f:
    json.dump(repo, f, ensure_ascii=False, indent=2)

print("index written, source id =", source_id)
