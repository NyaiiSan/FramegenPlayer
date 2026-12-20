"""Owner-authorized unsigned APK handoff via a GitHub draft or public HTTPS."""
import argparse
from contextlib import closing, contextmanager
import hashlib
import http.client
import ipaddress
import json
import os
from pathlib import Path
import re
import socket
import ssl
import subprocess
import sys
from urllib.parse import urljoin, urlsplit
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
    check(repo["id"] == REPO_ID and owner(repo["owner"]), "Unexpected repository or owner")
    return repo["default_branch"]


def upload(target):
    path = ROOT / "build/out" / name(target)
    check(path.is_file() and 0 < path.stat().st_size <= MAX_BYTES, "Missing or oversized unsigned APK")
    digest = sha256(path)
    check(path.with_suffix(".apk.sha256").read_text().strip() == f"{digest}  {path.name}",
          "APK differs from the local build checksum. Rebuild before uploading.")
    check(owner(api("user")), "Sign in to github.com with the repository owner account")
    default_branch = check_repo()
    tag = "unsigned-" + uuid.uuid4().hex
    repo = "github.com/" + REPO
    gh("release", "create", tag, str(path), "--draft", "--repo", repo, "--target", default_branch,
       "--title", f"Unsigned {target} {digest[:12]}", "--notes", "Temporary signing input. Do not publish.")
    print(f"Uploaded draft {tag}. To retry manually: target={target}, SHA-256={digest}", flush=True)
    gh("workflow", "run", "sign-only.yml", "--repo", repo, "--ref", default_branch,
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


def validate_digest(digest):
    check(re.fullmatch("[0-9a-f]{64}", digest), "Expected 64 lowercase SHA-256 characters")


def public_endpoint(url):
    check(url.isascii() and not re.search(r"[\x00-\x20\x7f\\]", url),
          "Use a URL-encoded HTTPS link")
    parsed = urlsplit(url)
    host = parsed.hostname
    check(parsed.scheme == "https" and host and re.fullmatch(r"[a-z0-9.-]+", host)
          and parsed.username is None and parsed.port in (None, 443) and not parsed.fragment,
          "Use a public HTTPS URL on port 443 without credentials or fragments")
    addresses = socket.getaddrinfo(host, 443, socket.AF_INET, socket.SOCK_STREAM)
    for *_, addr in addresses:
        ip = ipaddress.IPv4Address(addr[0])
        check(ip.is_global and not ip.is_multicast and str(ip) != "168.63.129.16",
              "Non-public or platform address rejected")
    path = parsed.path or "/"
    if parsed.query:
        path += "?" + parsed.query
    return host, addresses[0][-1], path


@contextmanager
def open_https(host, address, path):
    # Connect to the checked IP directly, preserving TLS hostname verification.
    # No environment proxies, cookies, GitHub tokens or authorization headers.
    context = ssl.create_default_context()
    with closing(http.client.HTTPSConnection(host, timeout=30, context=context)) as conn:
        with socket.create_connection(address, timeout=30) as raw:
            conn.sock = context.wrap_socket(raw, server_hostname=host)
        conn.request("GET", path, headers={"Connection": "close"})
        with conn.getresponse() as response:
            yield response


def fetch_url(url, digest, destination):
    validate_digest(digest)
    for _ in range(6):
        with open_https(*public_endpoint(url)) as response:
            if response.status in (301, 302, 303, 307, 308):
                location = response.getheader("Location")
                check(location, "Redirect has no destination")
                url = urljoin(url, location)
                continue
            check(response.status == 200, f"APK download failed (HTTP {response.status})")
            size = response.getheader("Content-Length")
            if size is not None:
                check(size.isdecimal() and 0 < int(size) <= MAX_BYTES, "Invalid APK size")
            total = 0
            actual = hashlib.sha256()
            with destination.open("xb") as out:
                while block := response.read(1024 * 1024):
                    total += len(block)
                    check(total <= MAX_BYTES, "APK exceeds 512 MiB")
                    actual.update(block)
                    out.write(block)
            check(total and (size is None or int(size) == total) and actual.hexdigest() == digest,
                  "Downloaded APK does not match the local build")
            print(f"Verified local SHA-256 {digest}")
            return
    raise ValueError("Too many HTTPS redirects")


def fetch(target, digest, destination):
    filename = name(target)
    validate_digest(digest)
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
    parser.add_argument("command", choices=("upload", "fetch", "fetch-url"))
    parser.add_argument("target", choices=("elite", "gen6"), nargs="?", default="elite")
    args = parser.parse_args()
    try:
        if args.command == "upload":
            upload(args.target)
        else:
            destination = Path(os.environ["RUNNER_TEMP"]) / "unsigned.apk"
            digest = os.environ["EXPECTED_SHA256"]
            if args.command == "fetch-url":
                fetch_url(os.environ["APK_URL"], digest, destination)
            else:
                fetch(args.target, digest, destination)
    except (OSError, http.client.HTTPException) as err:
        if args.command == "fetch-url":
            sys.exit("HTTPS download failed. Check public access, DNS and TLS certificate.")
        sys.exit(str(err))
    except (ValueError, subprocess.CalledProcessError, KeyError) as err:
        sys.exit(str(err))
