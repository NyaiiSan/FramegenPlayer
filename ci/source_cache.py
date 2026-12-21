"""Local, serial runner cache for downloads and pristine Git checkouts."""
import argparse
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import tarfile
import zipfile


def sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def cached(name, identity, populate, expected="", revision=""):
    root = Path(os.environ["FRAMEGEN_SOURCE_CACHE"])
    key = hashlib.sha256("\0".join(identity).encode()).hexdigest()
    data = root / key
    stamp = data.with_suffix(".sha256")
    if os.environ.get("FRAMEGEN_REFRESH_DOWNLOADS") != "true" and data.is_file() and stamp.is_file():
        digest = sha256(data)
        if stamp.read_bytes() == f"{digest} {revision}".encode() and (not expected or expected == digest):
            print(f"Cache hit: {name}", flush=True)
            return data, True

    # The dedicated runner runs one job at a time. Reuse staging names so a
    # cancelled multi-GB download doesn't leave another orphan on each retry.
    print(f"Fetching: {name}", flush=True)
    tmp = data.with_suffix(".part")
    pending = data.with_suffix(".pending")
    try:
        populate(tmp)
        digest = sha256(tmp)
        if not tmp.stat().st_size or (expected and digest != expected):
            raise ValueError(f"Invalid download or SHA-256 mismatch: {name}")
        pending.write_bytes(f"{digest} {revision}".encode())
        tmp.replace(data)
        pending.replace(stamp)
    finally:
        tmp.unlink(missing_ok=True)
        pending.unlink(missing_ok=True)
    return data, False


def download(url, dest, expected=""):
    def fetch(tmp):
        subprocess.run(["curl", "-fsSL", "--retry", "3", "--output", tmp, url], check=True)
        if dest.suffix == ".zip":
            with zipfile.ZipFile(tmp) as package:
                if not package.namelist() or package.testzip() is not None:
                    raise ValueError(f"Invalid ZIP: {dest.name}")
        elif ".tar." in dest.name:
            with tarfile.open(tmp) as package:
                if not package.getmembers():
                    raise ValueError(f"Empty archive: {dest.name}")

    data, _ = cached(dest.name, ("file", url, expected), fetch, expected)
    shutil.copyfile(data, dest)


def checkout(url, dest, ref, recursive=False, sparse=None):
    dest.mkdir(parents=True, exist_ok=True)
    git = ["git", "-C", dest]
    # HEAD moves. Keep just one snapshot per floating ref, replacing it
    # only after a fresh checkout at the new revision succeeds.
    revision = ref
    if ref == "HEAD":
        revision = subprocess.check_output(
            ["git", "ls-remote", "--exit-code", url, "HEAD"], text=True).split()[0]

    def verify():
        if len(revision) == 40:
            actual = subprocess.check_output([*git, "rev-parse", "HEAD"], text=True).strip()
            if actual != revision:
                raise ValueError(f"Unexpected Git revision: {dest.name}")

    def clone():
        subprocess.run([*git, "init", "-q"], check=True)
        subprocess.run([*git, "config", "remote.origin.url", url], check=True)
        filters = []
        if sparse:
            subprocess.run([*git, "sparse-checkout", "set", "--no-cone", sparse], check=True)
            subprocess.run([*git, "config", "remote.origin.promisor", "true"], check=True)
            filters = ["--filter=blob:none"]
        subprocess.run([*git, "fetch", "--depth=1", *filters, "origin", revision], check=True)
        subprocess.run([*git, "checkout", "-q", "--detach", "FETCH_HEAD"], check=True)
        verify()
        if recursive:
            subprocess.run([*git, "submodule", "update", "--init", "--recursive"], check=True)

    if not os.environ.get("FRAMEGEN_SOURCE_CACHE"):
        clone()
        return
    if any(dest.iterdir()):
        raise ValueError(f"Expected a clean checkout directory: {dest}")

    def snapshot(tmp):
        clone()
        # Preserve .git for version checks and submodules. Only pack before
        # patching/building, and always unpack into the disposable workspace.
        subprocess.run(["tar", "-cf", tmp, "-C", dest, "."], check=True)

    identity = ("git", url, ref, str(recursive), sparse or "")
    data, hit = cached(dest.name, identity, snapshot, revision=revision)
    if hit:
        subprocess.run(["tar", "-xf", data, "-C", dest], check=True)
        verify()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(required=True)
    file_cmd = commands.add_parser("file")
    file_cmd.set_defaults(run=download)
    file_cmd.add_argument("url")
    file_cmd.add_argument("dest", type=Path)
    file_cmd.add_argument("expected", nargs="?", default="")
    git_cmd = commands.add_parser("git")
    git_cmd.set_defaults(run=checkout)
    git_cmd.add_argument("url")
    git_cmd.add_argument("dest", type=Path)
    git_cmd.add_argument("ref")
    git_cmd.add_argument("--recursive", action="store_true")
    git_cmd.add_argument("--sparse")
    args = vars(parser.parse_args())
    args.pop("run")(**args)
