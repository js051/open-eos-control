"""Build a source-pinned ordinary debug APK for the external media acceptance driver."""

from __future__ import annotations

import argparse
import hashlib
import importlib.metadata
import json
import os
import re
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]


def git(*args):
    return (
        subprocess.check_output(["git", "-C", str(ROOT), *args], timeout=30)
        .decode()
        .strip()
    )


def source_identity(commit):
    if (
        not re.fullmatch(r"[a-f0-9]{40}", commit)
        or git("rev-parse", f"{commit}^{{commit}}") != commit
    ):
        raise ValueError("Select a full immutable Git commit, not a branch or tag")
    gradle = git("show", f"{commit}:android/app/build.gradle.kts")
    (code,) = re.findall(r"(?m)^\s*versionCode = (\d+)\s*$", gradle)
    (name,) = re.findall(r'(?m)^\s*versionName = "([^"]+)"\s*$', gradle)
    return {
        "app_commit": commit,
        "app_tree": git("rev-parse", f"{commit}^{{tree}}"),
        "version_code": int(code),
        "version_name": name,
    }


def file_hash(path):
    with Path(path).open("rb") as src:
        return hashlib.file_digest(src, "sha256").hexdigest()


def fixture_versions():
    return {p: importlib.metadata.version(p) for p in ("fastapi", "uvicorn", "pydantic", "Pillow")}


def private_output(path):
    resolved = path.resolve()
    if resolved.is_relative_to(ROOT.resolve()) or any(
        (parent / ".git").exists() for parent in (resolved, *resolved.parents)
    ):
        raise ValueError("Keep APK evidence and device logs outside Git worktrees")
    path.mkdir(parents=True, exist_ok=False)


def clean_source(commit):
    if git("rev-parse", "HEAD") != commit or git(
        "status", "--porcelain", "--untracked-files=all", "--", "android", "simulator", "contracts", "LICENSE"
    ):
        raise ValueError(
            "Build requires the selected checkout with clean Android, simulator, contract and license inputs"
        )


def prepare(args):
    identity = source_identity(args.source_commit)
    clean_source(args.source_commit)
    if any(
        key.startswith("OEC_ANDROID_SIGNING_") and value
        for key, value in os.environ.items()
    ):
        raise ValueError("Do not supply release signing material to acceptance builds")
    private_output(args.output_dir)
    android = ROOT / "android"
    wrapper = android / ("gradlew.bat" if os.name == "nt" else "gradlew")
    task = ["--no-daemon", ":app:assembleDebug", "-PlocalDebugApplicationIdSuffix=true"]
    launcher = [str(wrapper)] if os.name == "nt" else ["sh", str(wrapper)]
    subprocess.run([*launcher, *task], cwd=android, check=True, timeout=1200)
    clean_source(args.source_commit)
    apk = android / "app/build/outputs/apk/debug/app-debug.apk"
    certs = subprocess.check_output(
        [args.apksigner, "verify", "--print-certs", str(apk)], timeout=30
    ).decode()
    (signer,) = re.findall(
        r"Signer #\d+ certificate SHA-256 digest: ([a-f0-9]{64})", certs
    )
    inputs = {
        name: file_hash(ROOT / name)
        for name in git("ls-files", "android").splitlines()
        if name.endswith(
            (
                ".gradle",
                ".kts",
                ".properties",
                ".toml",
                ".lockfile",
                "gradle-wrapper.jar",
            )
        )
    }
    ref = args.output_dir / "expected-original.jpg"
    subprocess.run(
        [
            sys.executable,
            "-c",
            (
                "import main,sys; from pathlib import Path; "
                "Path(sys.argv[1]).write_bytes(main.capture_delivery_jpeg('original'))"
            ),
            str(ref.resolve()),
        ],
        cwd=ROOT / "simulator",
        check=True,
        timeout=30,
    )
    identity.update(
        schema=2,
        dependency_inputs_sha256=hashlib.sha256(
            json.dumps(inputs, sort_keys=True).encode()
        ).hexdigest(),
        apk_sha256=file_hash(apk),
        apk_signer_sha256=signer,
        fixture_sha256=file_hash(ROOT / "simulator/main.py"),
        expected_original_sha256=file_hash(ref),
        build_command="gradlew " + " ".join(task),
        simulator_dependencies=fixture_versions(),
        build_tools={
            "python": sys.version.split()[0],
            "gradle_wrapper_jar": file_hash(
                android / "gradle/wrapper/gradle-wrapper.jar"
            ),
        },
    )
    (args.output_dir / "identity.json").write_text(
        json.dumps(identity, indent=2) + "\n", encoding="utf-8"
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source-commit", required=True)
    parser.add_argument("--output-dir", required=True, type=Path)
    parser.add_argument("--apksigner", default="apksigner")
    prepare(parser.parse_args())


if __name__ == "__main__":
    main()
