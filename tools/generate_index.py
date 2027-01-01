#!/usr/bin/env python3
"""Generate katalog legacy anime: repo.json + index.min.json dari extension.json + APK di repo-branch/apk."""
import hashlib
import json
import pathlib
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent
OUT = ROOT / "repo-branch"


def source_id(name: str, lang: str, version_id: int) -> int:
    key = f"{name.lower()}/{lang}/{version_id}".encode()
    digest = hashlib.md5(key).digest()
    value = int.from_bytes(digest[:8], "big") & ((1 << 63) - 1)
    return value


def main() -> None:
    OUT.mkdir(exist_ok=True)
    (OUT / "apk").mkdir(exist_ok=True)
    (OUT / "icon").mkdir(exist_ok=True)
    entries = []
    for meta_path in sorted(ROOT.glob("src/id/*/extension.json")):
        meta = json.loads(meta_path.read_text())
        apk_name = f"tachirust-id.{meta['slug']}-v16.{meta['versionCode']}.apk"
        entries.append(
            {
                "name": f"Aniyomi: {meta['name']}",
                "pkg": meta["pkg"],
                "apk": apk_name,
                "lang": "id",
                "code": meta["versionCode"],
                "version": f"16.{meta['versionCode']}",
                "nsfw": 1 if meta.get("contentWarning") == "NSFW" else 0,
                "torrent": 0,
                "sources": [
                    {
                        "name": s["name"],
                        "lang": "id",
                        "id": str(source_id(s["name"], "id", s.get("versionId", 2))),
                        "baseUrl": s["baseUrl"],
                    }
                    for s in meta["sources"]
                ],
            }
        )
    (OUT / "index.min.json").write_text(json.dumps(entries, ensure_ascii=False, separators=(",", ":")))
    repo = {
        "meta": {
            "name": "TachiRust Anime Indonesia",
            "shortName": "TachiRust Anime",
            "website": "https://github.com/riskiozora12/tachirust-anime-extensions",
            "signingKeyFingerprint": sys.argv[1] if len(sys.argv) > 1 else "",
        }
    }
    (OUT / "repo.json").write_text(json.dumps(repo, ensure_ascii=False, indent=2))
    print(f"katalog {len(entries)} extension -> {OUT}")


if __name__ == "__main__":
    main()
