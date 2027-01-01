#!/usr/bin/env python3
"""Set signing secrets repo anime dari keystore extension yang sudah ada.
Nilai rahasia tidak pernah dicetak. Jalankan dengan pynacl:
  uv run --with pynacl python3 tools/set_signing_secrets.py <owner> <repo>
"""
import base64
import json
import pathlib
import sys
import urllib.error
import urllib.request

sys.path.insert(0, "/opt/muse/skills/custom-connector-setup/bin")
from dynamic_credentials import add_surrogate_to_request  # noqa: E402
from nacl import encoding, public  # noqa: E402

SIGNING_DIR = pathlib.Path.home() / "workspace/tachirust-extensions-signing"


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args):
        return None


def call(method, path, payload=None):
    data = json.dumps(payload).encode() if payload is not None else None
    req = urllib.request.Request(f"https://api.github.com{path}", data=data, method=method)
    req.add_header("Accept", "application/vnd.github+json")
    req.add_header("X-GitHub-Api-Version", "2022-11-28")
    if data:
        req.add_header("Content-Type", "application/json")
    add_surrogate_to_request(req, "custom.github-api", allowed_hosts=["api.github.com"])
    try:
        with urllib.request.build_opener(NoRedirect()).open(req, timeout=60) as r:
            return r.status, r.read().decode("utf-8", "ignore")
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode("utf-8", "ignore")[:300]


def main() -> int:
    owner, repo = sys.argv[1], sys.argv[2]
    private = json.loads((SIGNING_DIR / "private.json").read_text())
    keystore_b64 = base64.b64encode((SIGNING_DIR / "signing.keystore").read_bytes()).decode()
    secrets = {
        "SIGNING_KEYSTORE_BASE64": keystore_b64,
        "SIGNING_STORE_PASSWORD": private["password"],
        "SIGNING_KEY_ALIAS": private["alias"],
        "SIGNING_KEY_PASSWORD": private["password"],
    }
    status, body = call("GET", f"/repos/{owner}/{repo}/actions/secrets/public-key")
    if status != 200:
        print("public-key gagal", status, body)
        return 1
    key = json.loads(body)
    box = public.SealedBox(public.PublicKey(key["key"].encode(), encoding.Base64Encoder()))
    for name, value in secrets.items():
        encrypted = base64.b64encode(box.encrypt(value.encode())).decode()
        status, body = call(
            "PUT",
            f"/repos/{owner}/{repo}/actions/secrets/{name}",
            {"encrypted_value": encrypted, "key_id": key["key_id"]},
        )
        print(name, status)
        if status not in (201, 204):
            print(body)
            return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
