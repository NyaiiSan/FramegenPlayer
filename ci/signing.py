"""Owner-only handoff of unsigned APKs through unpublished GitHub releases."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import uuid

REPO = "NyaiiSan/FramegenPlayer"
OWNER_ID = 122692574
REPO_ID = 1501833943
ROOT = Path(__file__).resolve().parents[1]
MAX_BYTES = 512 * 1024 * 1024


def check(condition, message):
    if not condition:
        raise ValueError(message)


def name(target):
    check(target in ("elite", "gen6"), "Invalid target")
    return f"FrameGen-{target}-unsigned.apk"


def sha256(path):
    with path.open("rb") as f:
        digest = hashlib.sha256()
        for block in iter(lambda: f.read(1024 * 1024), b""):
            digest.update(block)
        return digest.hexdigest()


def gh(*args, **kwargs):
    return subprocess.run(["gh", *args], check=True, **kwargs)


def api(endpoint):
    return json.loads(gh("api", "--hostname", "github.com", endpoint, stdout=subprocess.PIPE).stdout)


def owner(user):
    return user.get("id") == OWNER_ID and user.get("type") == "User"


def check_repo():
    repo = api(f"repos/{REPO}")
    check(repo["id"] == REPO_ID and owner(repo["owner"]) and repo["default_branch"] == "main",
          "Unexpected repository, owner or default branch")


def upload(target):
    path = ROOT / "build/out" / name(target)
    check(path.is_file() and 0 < path.stat().st_size <= MAX_BYTES, "Missing or oversized unsigned APK")
    digest = sha256(path)
    check(path.with_suffix(".apk.sha256").read_text().strip() == f"{digest}  {path.name}",
          "APK differs from the local build checksum. Rebuild before uploading.")
    check(owner(api("user")), "Sign in to github.com with the repository owner account")
    check_repo()
    tag = "unsigned-" + uuid.uuid4().hex
    repo = "github.com/" + REPO
    gh("release", "create", tag, str(path), "--draft", "--repo", repo, "--target", "main",
       "--title", f"Unsigned {target} {digest[:12]}", "--notes", "Temporary signing input. Do not publish.")
    print(f"Uploaded draft {tag}. To retry manually: target={target}, SHA-256={digest}", flush=True)
    gh("workflow", "run", "sign-only.yml", "--repo", repo, "--ref", "main",
       "-f", f"target={target}", "-f", f"sha256={digest}")
    print(f"https://github.com/{REPO}/actions/workflows/sign-only.yml")


def matches(asset, filename, digest):
    return (asset.get("state") == "uploaded" and asset.get("name") == filename
            and owner(asset.get("uploader") or {}) and asset.get("digest") == f"sha256:{digest}"
            and type(asset.get("id")) is int and asset["id"] > 0
            and type(asset.get("size")) is int and 0 < asset["size"] <= MAX_BYTES)


def find_asset(releases, filename, digest):
    for release in releases:
        if release.get("draft") is True and owner(release.get("author") or {}):
            for asset in release["assets"]:
                if matches(asset, filename, digest):
                    return asset
    raise ValueError("No matching owner-uploaded APK in the 100 newest releases. "
                     "Check the draft, filename, target and local SHA-256.")


def fetch(target, digest, destination):
    filename = name(target)
    check(re.fullmatch("[0-9a-f]{64}", digest), "Expected 64 lowercase SHA-256 characters")
    check_repo()
    asset = find_asset(api(f"repos/{REPO}/releases?per_page=100"), filename, digest)
    endpoint = f"repos/{REPO}/releases/assets/{asset['id']}"
    # Use the numeric ID from this repo, never a user-provided URL or path.
    metadata = api(endpoint)
    check(matches(metadata, filename, digest) and metadata["id"] == asset["id"],
          "Asset owner or metadata changed")
    with destination.open("xb") as out:
        gh("api", "--hostname", "github.com", "-H", "Accept: application/octet-stream",
           endpoint, stdout=out)
    check(destination.stat().st_size == metadata["size"] and sha256(destination) == digest,
          "Downloaded APK does not match the local build")
    print(f"Verified owner {OWNER_ID}, asset {asset['id']}, SHA-256 {digest}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=("upload", "fetch"))
    parser.add_argument("target", choices=("elite", "gen6"), nargs="?", default="elite")
    args = parser.parse_args()
    try:
        if args.command == "upload":
            upload(args.target)
        else:
            fetch(args.target, os.environ["EXPECTED_SHA256"], Path(os.environ["RUNNER_TEMP"]) / "unsigned.apk")
    except (ValueError, OSError, subprocess.CalledProcessError, KeyError) as err:
        sys.exit(str(err))
