"""Verify the acceptance build receipt without building or signing an APK."""

import hashlib
import json
import os
import subprocess
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

from scripts.validation import android_normal_app_build as build


class OrdinaryBuildTests(unittest.TestCase):
    commit = "a" * 40
    tree = "b" * 40

    def test_private_output_rejects_another_worktree_before_creating_device_log_directory(self):
        with tempfile.TemporaryDirectory() as directory:
            other = Path(directory) / "other-worktree"
            other.mkdir()
            (other / ".git").write_text("gitdir: synthetic")
            evidence = other / "logs" / "journey"
            with self.assertRaisesRegex(ValueError, "outside Git worktrees"):
                build.private_output(evidence)
            self.assertFalse(evidence.parent.exists())

    def test_source_pin_requires_exact_commit_and_extracts_version_from_that_commit(
        self,
    ):
        with patch.object(
            build,
            "git",
            side_effect=[
                self.commit,
                '\n versionCode = 37\n versionName = "0.14.0"\n',
                self.tree,
            ],
        ) as git:
            for ref in ("dev", self.commit[:8], "--help"):
                with self.assertRaises(ValueError):
                    build.source_identity(ref)
            git.assert_not_called()
            self.assertEqual(
                build.source_identity(self.commit),
                {
                    "app_commit": self.commit,
                    "app_tree": self.tree,
                    "version_code": 37,
                    "version_name": "0.14.0",
                },
            )
            self.assertEqual(
                git.call_args_list[1].args,
                ("show", self.commit + ":android/app/build.gradle.kts"),
            )

    def test_wrong_checkout_or_uncommitted_android_and_simulator_sources_reject_build(
        self,
    ):
        for replies in ([self.tree], [self.commit, "?? simulator/other.py"]):
            with (
                self.subTest(replies=replies),
                patch.object(build, "git", side_effect=replies),
                self.assertRaises(ValueError),
            ):
                build.clean_source(self.commit)

    def test_receipt_only_after_successful_build_and_second_clean_check(self):
        with tempfile.TemporaryDirectory() as scratch:
            root = Path(scratch) / "repo"
            android = root / "android"
            apk = android / "app/build/outputs/apk/debug/app-debug.apk"
            wrapper = android / "gradle/wrapper/gradle-wrapper.jar"
            for path in (apk, wrapper, root / "simulator/main.py"):
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_bytes(b"synthetic")
            output = Path(scratch) / "private"
            args = SimpleNamespace(
                source_commit=self.commit, output_dir=output, apksigner="synthetic-tool"
            )

            def run(argv, **kwargs):
                if argv[1] == "-c":
                    Path(argv[-1]).write_bytes(b"synthetic original")
                else:
                    self.assertEqual(kwargs["cwd"], android)
                    self.assertIn("-PlocalDebugApplicationIdSuffix=true", argv)
                return subprocess.CompletedProcess(argv, 0)

            with (
                patch.object(build, "ROOT", root),
                patch.object(
                    build,
                    "source_identity",
                    return_value={
                        "app_commit": self.commit,
                        "app_tree": self.tree,
                        "version_name": "0.14.0",
                        "version_code": 37,
                    },
                ),
                patch.object(build, "clean_source") as clean,
                patch.object(
                    build, "git", return_value=wrapper.relative_to(root).as_posix()
                ),
                patch.dict(os.environ, {}, clear=True),
                patch.object(build.subprocess, "run", side_effect=run),
                patch.object(
                    build.subprocess,
                    "check_output",
                    return_value=b"Signer #1 certificate SHA-256 digest: " + b"a" * 64,
                ),
                patch.object(build.importlib.metadata, "version", return_value="1.0"),
            ):
                build.prepare(args)
                self.assertEqual(clean.call_count, 2)
                receipt = json.loads((output / "identity.json").read_text())
                self.assertEqual(
                    receipt["apk_sha256"], hashlib.sha256(b"synthetic").hexdigest()
                )
                self.assertEqual(
                    receipt["expected_original_sha256"],
                    build.file_hash(output / "expected-original.jpg"),
                )
                self.assertEqual(receipt["version_code"], 37)
                args.output_dir = Path(scratch) / "failed"
                with (
                    patch.object(
                        build.subprocess,
                        "run",
                        side_effect=subprocess.CalledProcessError(1, "gradle"),
                    ),
                    self.assertRaises(subprocess.CalledProcessError),
                ):
                    build.prepare(args)
                self.assertFalse((args.output_dir / "identity.json").exists())
