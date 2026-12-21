"""Build an unsigned ARM64 release on Linux with Docker. No Actions runner required."""
import argparse
import hashlib
import os
from pathlib import Path
import platform
import re
import shutil
import subprocess
import sys
import tempfile
import zipfile

import signing

ROOT = signing.ROOT
APK = "app/build/outputs/apk/default/release/app-default-arm64-v8a-release-unsigned.apk"
GENERATED = ("libs", "qnnLibs", "assets/anvil", "assets/lsfg")
SOURCES = ("app/src", "app/build.gradle", "anvil", "buildscripts", "ci", "gradle",
           "gradlew", "gradle.properties", "build.gradle", "settings.gradle", "LICENSE")


def snapshot(work):
    # Include current source edits, but never mount the checkout, .git or the user's home.
    files = subprocess.check_output(
        ["git", "ls-files", "-z", "--cached", "--others", "--exclude-standard", "--", *SOURCES],
        cwd=ROOT)
    digest = hashlib.sha256()
    for raw in sorted(set(files.split(b"\0")) - {b""}):
        rel = os.fsdecode(raw)
        src = ROOT / rel
        if src.is_symlink() or not src.resolve().is_relative_to(ROOT):
            raise ValueError(f"Unexpected link in build inputs: {rel}")
        if not src.is_file():  # unstaged deletion
            continue
        dest = work / rel
        dest.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(src, dest)
        if rel.startswith(("anvil/", "buildscripts/", "ci/", "app/src/main/jni/", "gradle/")) or rel.endswith((".gradle", ".properties")):
            digest.update(raw + b"\0" + signing.sha256(dest).encode())
    return digest.hexdigest()


def image(work, file, *args):
    with (work / "ci" / file).open("rb") as recipe:
        return subprocess.check_output(["docker", "build", "-q", *args, "-"], stdin=recipe,
                                       text=True).strip()


def save_native(main, archive, key):
    tmp = archive.with_suffix(".tmp")
    with zipfile.ZipFile(tmp, "w") as bundle:
        for folder in GENERATED:
            source = main / folder
            if not source.is_dir():
                raise ValueError(f"Missing generated folder: {source}")
            for path in source.rglob("*"):
                if path.is_file():
                    bundle.write(path, path.relative_to(main))
        bundle.comment = key
    tmp.replace(archive)


def restore_native(main, archive, key):
    if not archive.exists():
        return False
    with zipfile.ZipFile(archive) as bundle:
        if bundle.comment != key:
            return False
        for entry in bundle.namelist():
            if ".." in Path(entry).parts or not any(entry.startswith(f + "/") for f in GENERATED):
                raise ValueError("Unexpected native cache entry. Use --rebuild.")
        bundle.extractall(main)
    return True


def build(work, cache, target, rebuild):
    fingerprint = snapshot(work)
    versions = (work / "buildscripts/include/depinfo.sh").read_text()
    sdk = re.search(r"^v_sdk=([0-9]+_latest)$", versions, re.M)
    if not sdk:
        raise ValueError("Unknown Android command-line tools version in depinfo.sh")
    print("Preparing Linux build image and Android SDK...", flush=True)
    builder = image(work, "Dockerfile.linux", "--build-arg", f"SDK_TOOLS={sdk.group(1)}")
    runner_sdk = os.environ.get("FRAMEGEN_RUNNER_SDK")
    if runner_sdk and not (Path(runner_sdk) / "licenses/android-sdk-license").is_file():
        raise ValueError("Runner needs a provisioned Android SDK with accepted licenses")
    for folder in ("home", "sdk", "gradle"):
        (cache / folder).mkdir(exist_ok=True)

    # The runner's cleanup hooks wipe the entire checkout, including /cache.
    # Keep only dependency downloads outside it, never Gradle init scripts,
    # project build caches, previously built native binaries or signing data.
    sources = []
    gradle = []
    if runner_sdk:
        root = Path(os.environ.get("FRAMEGEN_RUNNER_ROOT", ""))
        if not root.is_absolute() or root == root.parent:
            raise ValueError("Set FRAMEGEN_RUNNER_ROOT to the dedicated runner directory")
        downloads = root.resolve() / "dependencies-v1"

        def mount(folder):
            path = downloads / folder
            if path.resolve() != path or path.is_relative_to(ROOT.resolve()):
                raise ValueError(f"Unsafe runner dependency directory: {path}")
            path.mkdir(mode=0o700, parents=True, exist_ok=True)
            (cache / folder).mkdir(parents=True, exist_ok=True)
            return ["-v", f"{path}:/cache/{folder}"]

        sources = mount("sources") + ["-e", "FRAMEGEN_SOURCE_CACHE=/cache/sources"]
        if os.environ.get("FRAMEGEN_REFRESH_DOWNLOADS") == "true":
            sources.extend(["-e", "FRAMEGEN_REFRESH_DOWNLOADS=true"])
        gradle = mount("gradle/wrapper/dists") + mount("gradle/caches/modules-2")
        print(f"Runner dependency cache: {downloads}", flush=True)

    def run(container, *cmd, env=(), interactive=False, dependencies=()):
        opts = ["-it"] if interactive and sys.stdin.isatty() and sys.stdout.isatty() else []
        if runner_sdk:
            opts.extend(["--label", "dev.framegen.runner=framegen-debian",
                         "-v", f"{runner_sdk}:/cache/sdk:ro", *dependencies])
        for item in env:
            opts.extend(["-e", item])
        subprocess.run(["docker", "run", "--rm", "--user", f"{os.getuid()}:{os.getgid()}",
                        "-v", f"{work}:/work", "-v", f"{cache}:/cache", "-w", "/work",
                        "-e", "GITHUB_WORKSPACE=/work", "-e", f"FRAMEGEN_GROUP={target}",
                        *opts, container, *cmd], check=True)

    run(builder, "bash", "ci/android-sdk.sh", interactive=True)
    run(builder, "bash", "-ec", """
        python3 -m unittest discover -s ci -p 'test_*.py'
        clang-18 -std=c11 -O2 -Wall -Werror -fsanitize=address,undefined ci/test_framegen.c -lm -o /tmp/framegen
        /tmp/framegen
    """)
    main = work / "app/src/main"
    archive = cache / f"{target}.zip"
    key = f"{target}:{builder}:{fingerprint}".encode()
    cached = not runner_sdk and not rebuild and restore_native(main, archive, key)
    if cached:
        print(f"Reusing {target} native libraries and models", flush=True)
        run(builder, "bash", "ci/gradle.sh", ":app:testDefaultDebugUnitTest", ":app:assembleDefaultRelease")
    else:
        print(f"Building {target} native libraries and models...", flush=True)
        run(builder, "bash", "ci/gradle.sh", ":app:compileDefaultReleaseKotlin", ":app:testDefaultDebugUnitTest",
            dependencies=gradle)
        run(builder, "bash", "ci/lsfg.sh", dependencies=sources)
        converter = image(work, "Dockerfile")
        run(converter, "bash", "ci/prepare.sh", "--inside-converter",
            env=("HOME=/tmp", "GITHUB_ENV=/work/.qairt-env"), dependencies=sources)
        qairt = (work / ".qairt-env").read_text().strip()
        if not re.fullmatch(r"QAIRT_SDK_ROOT=/work/\.local/ci/qairt/[0-9.]+", qairt):
            raise ValueError("Missing QAIRT SDK path")
        run(builder, "bash", "ci/build.sh", env=(qairt, "BUILD_UNSIGNED_RELEASE=1"),
            dependencies=sources + gradle)
    run(builder, "bash", "ci/check-unsigned.sh", APK)
    if not runner_sdk and not cached:
        save_native(main, archive, key)
    output = ROOT / "build/out" / signing.name(target)
    output.parent.mkdir(parents=True, exist_ok=True)
    tmp = output.with_suffix(".apk.tmp")
    shutil.copyfile(work / APK, tmp)
    digest = signing.sha256(tmp)
    tmp.replace(output)
    output.with_suffix(".apk.sha256").write_text(f"{digest}  {output.name}\n")
    print(f"{output}\nSHA-256: {digest}", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("target", choices=("elite", "gen6"), nargs="?", default="elite")
    parser.add_argument("--sign", action="store_true", help="Upload to a draft and request GitHub signing via gh")
    parser.add_argument("--rebuild", action="store_true", help="Rebuild native libraries and models")
    args = parser.parse_args()
    if platform.system() != "Linux" or platform.machine() != "x86_64":
        sys.exit("Run on x86_64 Linux with Git and Docker installed.")
    for tool in ("docker", "git"):
        if not shutil.which(tool):
            sys.exit(f"Missing {tool}. Install it and retry.")
    import fcntl
    base = ROOT / ".local/linux"
    cache = base / "cache"
    cache.mkdir(parents=True, exist_ok=True)
    with (base / "build.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        with tempfile.TemporaryDirectory(dir=base) as temp:
            build(Path(temp), cache, args.target, args.rebuild)
        if args.sign:
            signing.upload(args.target)


if __name__ == "__main__":
    try:
        main()
    except (OSError, subprocess.CalledProcessError, ValueError, zipfile.BadZipFile) as err:
        sys.exit(str(err))
