#!/usr/bin/env python3
"""Export bounded, synthetic-only recovery and media evidence.

The Apple-only dev workflow invokes this helper after its existing tests. It reads
an existing result bundle only; it neither runs tests nor changes their outcome.
Requires an existing macOS host with Xcode 16+ xcresulttool; no installs or
legacy/full dumps.
Apple documents the modern commands and their runtime help in:
https://developer.apple.com/documentation/xcode-release-notes/xcode-16_3-release-notes
The original xcresult remains the source of truth, including failure details.
"""

from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
import re
import stat
import subprocess
import tempfile


TESTS = (
    "testPreviousConnectionWarningStaysSeparateFromNewConnectionStop",
    "testShutterRecoveryStopRemainsReachableAcrossLanguagesFontsAndRotation",
    "testRecoverySheetStopAndDisconnectHaveIndependentHitTargets",
    "testCanonicalMetadataBatchReviewCancellationAndExactReadbackInBothLanguages",
    "testCanonicalRecordingStopReviewsNewlyVisibleVideoAndPreparesOriginalInBothLanguages",
    "testOfflineMediaDateRangeApplyCancelAndClearInBothLanguages",
    "testOfflineMediaGridFiltersPhotosAndVideos",
    "testDirectCCAPIControlsReachTheRunningCameraSimulator",
    "testRealDocumentPickerCancellationAndReopeningAfterReconnectInBothLanguages",
    "testRealPickerSelectionCancelOrLostAckKeepsUncertaintyAcrossReconnect",
    "testCanonicalCaptureReviewRetriesReadsAndFailedPreviewOriginalWithoutReshooting",
)
MEDIA_PHASES = dict(zip(TESTS[3:], ("metadata-menu", "recording-review", "date-reopen", "grid-initial", "white-balance-tap", "picker-cancel", "picker-selection", "capture-original-recovery")))
EXTRA_MEDIA_PHASES = {
    "testDirectCCAPIControlsReachTheRunningCameraSimulator": ("direct-capture-mode",),
}
MEDIA_CONTROLS = (
    "media-mutation-menu", "media-date-range", "media-date-apply", "media-date-cancel",
    "media-filter", "capture-review-status", "capture-review-retry", "latest-media-button",
    "media-library-summary-complete", "media-library-summary-failed",
    "live-view-interaction-surface", "live-view-decoded-frame", "live-view-start-again-button",
    "more-actions-button", "live-view-tap-action-control",
    "capture-mode-picker", "capture-mode-apply",
    "shooting-setting-open-result", "shooting-setting-outcome", "shooting-setting-new",
    "capture-segment-photo", "capture-segment-video",
    "picker-cancel-en", "picker-cancel-zh", "picker-browse-en", "picker-browse-zh",
    "picker-synthetic-cell", "picker-synthetic-text", "picker-synthetic-folder", "media-upload-document-picker",
    "picker-synthetic-folder-cell", "media-native-menu-target",
    "capture-original-share", "capture-original-download", "capture-original-cancel", "capture-original-alert",
    "media-upload-complete", "media-upload-uncertain", "media-upload-not-sent",
    "media-upload-recovery", "media-upload-error", "cancel-media-upload-status",
)

HIT_TARGET_CASES = (
    "english-UICTContentSizeCategoryXS-1-active",
    "english-UICTContentSizeCategoryXS-3-unknown",
    "traditionalChinese-UICTContentSizeCategoryAccessibilityXXXL-1-unknown",
    "traditionalChinese-UICTContentSizeCategoryAccessibilityXXXL-4-active",
)
RECONNECT_PHASES = ("before-reconnect", "after-reconnect", "failed-reconnect")
MATRIX_SAMPLES = (
    "shutter-recovery-english-UICTContentSizeCategoryXS-active-1",
    "shutter-recovery-english-UICTContentSizeCategoryAccessibilityXXXL-unknown-3",
    "shutter-recovery-traditionalChinese-UICTContentSizeCategoryXS-unknown-1",
    "shutter-recovery-traditionalChinese-UICTContentSizeCategoryAccessibilityXXXL-active-4",
)
MAX_ARTIFACT_BYTES = 24 * 1024 * 1024  # Below the 32 MiB materialization limit, even zipped.
SUMMARY_RESERVE = 64 * 1024
MAX_PNG_BYTES = 4 * 1024 * 1024
MAX_TEXT_BYTES = 16 * 1024
MAX_JSON_BYTES = 2 * 1024 * 1024
MAX_FILES = 64
PNG_SIGNATURE = b"\x89PNG\r\n\x1a\n"
RESULTS = {"Passed", "Failed", "Skipped", "Expected Failure", "Unknown"}


class EvidenceError(Exception):
    """Messages must be fixed diagnostics, never raw tool output or device data."""


def command(arguments: list[str]) -> bytes:
    """Bound time and bytes read; never publish arbitrary stdout/stderr."""
    try:
        with tempfile.TemporaryFile() as output:
            process = subprocess.run(
                ["xcrun", "xcresulttool", *arguments], stdout=output,
                stderr=subprocess.DEVNULL, timeout=90, check=False,
            )
            if process.returncode:
                operation = " ".join(arguments[:2])
                raise EvidenceError(f"xcresulttool {operation} failed (exit {process.returncode}); original xcresult retained")
            output.seek(0)
            data = output.read(MAX_JSON_BYTES + 1)
            if len(data) > MAX_JSON_BYTES:
                raise EvidenceError("xcresulttool output exceeded the JSON/help size limit")
            return data
    except FileNotFoundError as error:
        raise EvidenceError("Xcode xcresulttool is unavailable") from error
    except subprocess.TimeoutExpired as error:
        raise EvidenceError("xcresulttool command exceeded the 90-second limit") from error


def read_json(data: bytes):
    if len(data) > MAX_JSON_BYTES:
        raise EvidenceError("JSON exceeded the size limit")
    try:
        return json.loads(data)
    except (ValueError, UnicodeError) as error:
        raise EvidenceError("xcresulttool returned invalid JSON") from error


def selected_tests(payload: object) -> dict[str, dict]:
    if not isinstance(payload, dict) or not isinstance(payload.get("testNodes"), list):
        raise EvidenceError("Unsupported xcresulttool test tree schema")
    selected: dict[str, dict] = {}
    pending = list(payload["testNodes"])
    while pending:
        node = pending.pop()
        if not isinstance(node, dict):
            raise EvidenceError("Unsupported xcresulttool test node schema")
        children = node.get("children", [])
        if not isinstance(children, list):
            raise EvidenceError("Unsupported xcresulttool test children schema")
        pending.extend(children)
        if node.get("nodeType") != "Test Case":
            continue
        identifier = node.get("nodeIdentifier", "")
        for name in TESTS:
            if identifier not in (f"OpenEOSControlUITests/{name}", f"OpenEOSControlUITests/{name}()"):
                continue
            result = node.get("result")
            result = result if isinstance(result, str) and result in RESULTS else "Unknown"
            entry = selected.setdefault(name, {"identifier": identifier, "results": []})
            if result not in entry["results"]:
                entry["results"].append(result)
    return selected


def attachment_name(suggested: object, test: str) -> str | None:
    if not isinstance(suggested, str) or len(suggested) > 256:
        return None
    if test == TESTS[0]:
        base = r"(?:previous-warning-and-current-stop|shutter-recovery-disconnect-(?:before|after)-tap(?:-geometry)?)"
    elif test == TESTS[1]:
        base = "(?:" + "|".join(map(re.escape, MATRIX_SAMPLES)) + ")"
    elif test == TESTS[2]:
        cases = "(?:" + "|".join(map(re.escape, HIT_TARGET_CASES)) + ")"
        reconnect = "(?:" + "|".join(RECONNECT_PHASES) + ")"
        base = (rf"(?:shutter-recovery-disconnect-{cases}-before-disconnect(?:-geometry)?|"
                rf"shutter-recovery-connect-{cases}-{reconnect}(?:-geometry)?|"
                rf"shutter-recovery-sheet-stop-{cases})")
    elif test in MEDIA_PHASES:
        phases = (MEDIA_PHASES[test],) + EXTRA_MEDIA_PHASES.get(test, ())
        allowed = "|".join(map(re.escape, phases))
        base = rf"media-ui-(?:{allowed})-(?:english|traditionalChinese)(?:-geometry)?"
    else:
        return None
    # Xcode may append a counter/UUID and a file extension to the supplied name.
    match = re.fullmatch(rf"({base})(?:_[A-Za-z0-9-]+)*(?:\.(?:png|txt))?", suggested)
    return match[1] if match else None


def attachment_priority(name: str) -> tuple[int, bool, str]:
    if name.startswith("shutter-recovery-connect-"):
        priority = 0 if name.removesuffix("-geometry").endswith("-failed-reconnect") else 2
    else:
        priority = 1
    # Keep the failed-wait diagnosis first, followed by original hit-target proof.
    # Within each group, preserve the small geometry files before larger PNGs.
    return priority, not name.endswith("-geometry"), name


def geometry_text(data: bytes) -> bytes:
    """Accept only fixed IDs, geometry and booleans emitted by the UI fixture."""
    try:
        text = data.decode("utf-8")
    except UnicodeError as error:
        raise EvidenceError("Geometry attachment is not UTF-8") from error
    number = r"(?:[+-]?(?:\d+(?:\.\d+)?(?:[eE][+-]?\d+)?|inf|nan))"
    rect = rf"\({number}, {number}, {number}, {number}\)"
    control = r"(?:disconnect-menu-button|release-shutter-button|shutter-button|more-actions-button|connect-button)"
    phases = "|".join(map(re.escape, ("before-tap", "after-tap", *(
        case + "-before-disconnect" for case in HIT_TARGET_CASES
    ))))
    patterns = (
        rf"\[OEC_SHUTTER_DISCONNECT_GEOMETRY\] (?:{phases})",
        rf"window={rect}",
        r"more-actions-sheet-exists=(?:true|false)",
        rf"{control} count=\d+",
        rf"{control}\[[0-3]\] enabled=(?:true|false) hittable=(?:true|false) frame={rect}",
        rf"(?:release-shutter-button|shutter-button)\[[0-3]\] disconnect-overlap={rect} contains-disconnect-center=(?:true|false)",
        r"(?:shutter-release-warning|previous-shutter-release-warning|camera-model-status)-exists=(?:true|false)",
    )
    lines = text.splitlines()
    if lines and lines[0].startswith("[OEC_SHUTTER_CONNECT_GEOMETRY]"):
        reconnect_phases = "|".join(re.escape(f"{case}-{phase}")
                                    for case in HIT_TARGET_CASES for phase in RECONNECT_PHASES)
        peers = (r"(?:offline-preview-button|release-shutter-button|disconnect-menu-button|"
                 r"more-actions-button|preset-http-button|preset-https-button|preset-simulator-button)")
        buttons = rf"(?:connect-button|{peers})"
        # Keep the new reconnect schema separate; do not broaden disconnect text.
        patterns = (
            rf"\[OEC_SHUTTER_CONNECT_GEOMETRY\] (?:{reconnect_phases})",
            rf"(?:window|connection-scroll-view-frame|connect-visible-frame)={rect}",
            r"(?:connection-scroll-view-exists|connect-center-in-viewport|connect-fully-in-viewport|"
            r"shutter-release-warning-exists|previous-shutter-release-warning-exists|camera-model-status-exists|"
            r"model-fixture-session-1|model-fixture-session-2|offline-preview-visible)=(?:true|false)",
            r"(?:keyboard|alert)-count=\d+",
            rf"{buttons} count=\d+",
            rf"{buttons}\[[0-3]\] enabled=(?:true|false) hittable=(?:true|false) frame={rect}",
            rf"{peers}\[[0-3]\] connect-overlap={rect} contains-connect-center=(?:true|false)",
        )
    if lines and lines[0].startswith("[OEC_MEDIA_UI_GEOMETRY]"):
        phases = "|".join(map(re.escape, (*MEDIA_PHASES.values(),
            *(phase for extra in EXTRA_MEDIA_PHASES.values() for phase in extra))))
        controls = "|".join(map(re.escape, MEDIA_CONTROLS))
        patterns = (
            rf"\[OEC_MEDIA_UI_GEOMETRY\] (?:{phases})-(?:english|traditionalChinese)",
            rf"window={rect}",
            r"app-state=[0-4]",
            rf"(?:{controls}) count=\d+",
            rf"(?:picker-cancel-en|picker-cancel-zh|picker-synthetic-folder-cell|media-native-menu-target)\[0\] frame={rect}",
            rf"(?:{controls})\[[0-3]\] enabled=(?:true|false) hittable=(?:true|false) frame={rect}",
            r"(?:synthetic-photo|synthetic-video|date-start|date-end)-exists=(?:true|false)",
            r"capture-segment-(?:photo|video)\[[0-3]\] selected=(?:true|false)",
        )
    if not lines or len(lines) > 128 or any(
        not any(re.fullmatch(pattern, line) for pattern in patterns) for line in lines
    ):
        raise EvidenceError("Geometry attachment contains unsupported fields")
    return ("\n".join(lines) + "\n").encode("utf-8")


def collect_attachments(staging: Path, output: Path, test: str, report: dict,
                        budget: int = MAX_ARTIFACT_BYTES - SUMMARY_RESERVE) -> None:
    manifest = staging / "manifest.json"
    if not manifest.is_file() or manifest.is_symlink() or manifest.stat().st_size > MAX_JSON_BYTES:
        raise EvidenceError("Missing, unsafe or oversized attachment manifest")
    groups = read_json(manifest.read_bytes())
    if not isinstance(groups, list):
        raise EvidenceError("Unsupported attachment manifest schema")
    candidates = []
    for group in groups:
        if not isinstance(group, dict) or not isinstance(group.get("attachments"), list):
            raise EvidenceError("Unsupported attachment manifest group schema")
        for attachment in group["attachments"]:
            if not isinstance(attachment, dict):
                raise EvidenceError("Unsupported attachment entry schema")
            name = attachment_name(attachment.get("suggestedHumanReadableName"), test)
            if name is not None:
                candidates.append((name, attachment.get("exportedFileName")))
    if len(candidates) > 1024:
        raise EvidenceError("Attachment manifest exceeded the entry limit")
    for name, filename in sorted(candidates, key=lambda item: attachment_priority(item[0])):
        if not isinstance(filename, str) or Path(filename).name != filename or "\\" in filename:
            raise EvidenceError("Unsafe attachment filename")
        source = staging / filename
        if source.is_symlink() or not source.is_file():
            raise EvidenceError("Missing or unsafe selected attachment")
        is_text = name.endswith("-geometry")
        extension = ".txt" if is_text else ".png"
        if source.suffix.lower() != extension:
            report["warnings"].append("Selected attachment has an unsupported file type")
            continue
        limit = MAX_TEXT_BYTES if is_text else MAX_PNG_BYTES
        if source.stat().st_size > limit:
            report["warnings"].append(f"Omitted oversized attachment: {name}")
            continue
        data = source.read_bytes()
        if is_text:
            data = geometry_text(data)
        elif not data.startswith(PNG_SIGNATURE):
            raise EvidenceError("Selected screenshot is not a PNG")
        if len(report["files"]) >= MAX_FILES or report["bytes"] + len(data) > budget:
            report["warnings"].append(f"Omitted attachment at artifact size/count limit: {name}")
            continue
        # Preserve retry evidence without trusting Xcode's exported UUID/paths.
        destination = f"{len(report['files']) + 1:02d}-{name}{extension}"
        (output / destination).write_bytes(data)
        report["bytes"] += len(data)
        report["files"].append({"file": destination, "test": test, "bytes": len(data)})


def export_evidence(bundle: Path, output: Path, run=command, *, picker_container: Path | None = None) -> dict:
    report = {"scope": "Synthetic iOS Simulator recovery and media; no physical-camera validation",
              "status": "incomplete", "tests": {}, "files": [], "bytes": 0, "warnings": []}
    # The bounded fixture journals cannot be recovered from the archived xcresult.
    if picker_container is not None:
        collect_picker_journal(picker_container, output, report)
        collect_capture_mode_journal(picker_container, output, report)
    if not bundle.is_dir():
        report["warnings"].append("No xcresult bundle; tests may not have started")
        return report
    try:
        for arguments, flags in (
            (["help", "export", "attachments"], ("--path", "--output-path", "--test-id")),
            (["help", "get", "test-results", "tests"], ("--path",)),
        ):
            help_text = run(arguments).decode("utf-8", errors="replace")
            if any(flag not in help_text for flag in flags):
                raise EvidenceError("Required Xcode 16+ commands/flags unsupported; original xcresult retained")
        tests = selected_tests(read_json(run(["get", "test-results", "tests", "--path", str(bundle)])))
        # Keep failures (including failed retries) ahead of screenshots from passing
        # tests, preserving the existing Stop/Disconnect priority within each group.
        order = (TESTS[2], TESTS[0], TESTS[1], *TESTS[3:])
        for test in sorted(order, key=lambda name: "Failed" not in tests.get(name, {}).get("results", ())):
            if test not in tests:
                report["warnings"].append(f"Test not found in xcresult: {test}")
                continue
            report["tests"][test] = tests[test]["results"]
            before = len(report["files"])
            try:
                with tempfile.TemporaryDirectory(prefix="ios-ui-export-") as temporary:
                    staging = Path(temporary)
                    run(["export", "attachments", "--path", str(bundle),
                         "--output-path", str(staging), "--test-id", tests[test]["identifier"]])
                    collect_attachments(staging, output, test, report)
            except EvidenceError as error:
                report["warnings"].append(f"{test}: {error}")
            if len(report["files"]) == before:
                report["warnings"].append(f"No selected attachments exported: {test}")
        if not report["warnings"]:
            report["status"] = "exported"
    except EvidenceError as error:
        report["warnings"].append(str(error))
    except OSError:
        report["warnings"].append("Evidence export encountered a filesystem error")
    return report


def _collect_fixture_journal(container: Path, output: Path, report: dict, *,
                             source_name: str, name: str, pattern: str, label: str,
                             optional: bool = False) -> None:
    """Read one fixture-only cache file, never enumerate the simulator container."""
    source = container / "Library" / "Caches" / source_name
    try:
        if any(p.is_symlink() for p in (container, container / "Library", source.parent, source)):
            raise EvidenceError("Unsafe fixture journal path")
        try:
            fd = os.open(source, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
        except FileNotFoundError:
            if optional:
                return
            raise
        with os.fdopen(fd, "rb") as stream:
            info = os.fstat(stream.fileno())
            if not stat.S_ISREG(info.st_mode) or info.st_size > MAX_TEXT_BYTES:
                raise EvidenceError("Unsupported fixture journal size/type")
            data = stream.read(MAX_TEXT_BYTES + 1)
        if not data or len(data) > MAX_TEXT_BYTES:
            raise EvidenceError("Empty or oversized fixture journal")
        text = data.decode("ascii")
        lines = text.splitlines()
        if len(lines) > 128 or any(re.fullmatch(pattern, line) is None for line in lines):
            raise EvidenceError("Fixture journal contains unsupported fields")
        if len(report["files"]) >= MAX_FILES or report["bytes"] + len(data) > MAX_ARTIFACT_BYTES - SUMMARY_RESERVE:
            raise EvidenceError("Fixture journal omitted at artifact size/count limit")
        with (output / name).open("xb") as stream:
            stream.write(data)
        report["bytes"] += len(data)
        report["files"].append({"file": name, "test": label, "bytes": len(data)})
    except FileNotFoundError:
        report["warnings"].append(f"No {label} journal")
    except (OSError, UnicodeError):
        report["warnings"].append("Fixture journal could not be safely read")
    except EvidenceError as error:
        report["warnings"].append(str(error))


PICKER_STAGES = (
    "selection-created", "coordinator-created", "controller-created",
    "presentation-requested", "presentation-completed", "presenter-retained", "presenter-disappeared",
    "selected", "cancelled", "dismantle", "retirement-observed",
    "retirement-no-modal", "retirement-dismiss", "transition-registered",
    "transition-completed", "dismiss-completed", "completion-begin",
    "completion-end", "delegate-returning", "sheet-clear", "sheet-disappeared",
    "sheet-dismissed", "upload-returned", "outcome-not-sent", "outcome-uncertain",
    "outcome-verified", "presenter-deinit", "coordinator-deinit", "session-retired",
    "identity-picker-matches", "identity-requested-host-alive", "identity-requested-host-attached",
    "identity-original-presenter-known", "identity-original-presenter-alive",
    "identity-current-is-requested-host", "identity-current-is-host-ancestor",
    "identity-ancestry-complete", "identity-current-is-original-presenter",
)
PICKER_OPENING_SLOTS = range(1, 17)


def collect_picker_journal(container: Path, output: Path, report: dict) -> None:
    legacy = r"(?:success|cancel|lost-ack) (?:coordinator-created|controller-created|selected|cancelled|dismantle|completion-begin|completion-end) presented=[01] transitioning=[01] dismissing=[01]"
    current_fields = (r" ms=(?:0|[1-9][0-9]{0,5}) "
                      r"language=(?:english|traditionalChinese) scenario=(?:success|cancel|lost-ack) "
                      r"stage=(?:" + "|".join(PICKER_STAGES) + r") "
                      r"presented=[01] transitioning=[01] dismissing=[01] flag=[01]")
    current = r"v2 ticket=[1-9][0-9]{0,3}" + current_fields
    _collect_fixture_journal(container, output, report,
        source_name="eos-picker-lifecycle.txt", name="picker-lifecycle.txt", label="synthetic-picker-lifecycle",
        pattern="(?:" + legacy + "|" + current + ")")
    # Exact, optional paths only. A slot cannot contain a legacy or different
    # ticket's record, and no directory listing can admit other app data.
    for slot in PICKER_OPENING_SLOTS:
        _collect_fixture_journal(container, output, report,
            source_name=f"eos-picker-lifecycle-opening-{slot}.txt",
            name=f"picker-lifecycle-opening-{slot}.txt", label="synthetic-picker-lifecycle-opening",
            pattern=f"v2 ticket={slot}" + current_fields, optional=True)


def collect_capture_mode_journal(container: Path, output: Path, report: dict) -> None:
    _collect_fixture_journal(container, output, report,
        source_name="eos-capture-mode-trace.txt", name="capture-mode-trace.txt", label="synthetic-capture-mode",
        pattern=r"(?:english|traditionalChinese) (?:camera|simulator) stage=(?:touchBegan|pickerSelection|request|rejected|localFallback|alreadyConfigured|dispatch|settled) requested=(?:photo|video) current=(?:photo|video) stopRequired=(?:true|false) bulb=(?:true|false) settingBusy=(?:true|false) captureBusy=(?:true|false) recordingBusy=(?:true|false)")


def write_summary(output: Path, report: dict) -> None:
    # Never dump test logs, failure messages, device IDs, raw manifests or metadata.
    lines = ["# iOS recovery and media UI evidence", "", report["scope"], "",
             f"Evidence status: {report['status']}",
             f"Exported {len(report['files'])} files / {report['bytes']} bytes (24 MiB artifact cap).",
             "Test outcomes below are independent of evidence export success.",
             "This exporter does not run tests or change their results; the workflow retains the original xcresult.",
             "Selected evidence includes up to four representative matrix PNGs from the supplied bundle.", ""]
    lines.extend(f"- {test}: {', '.join(results)}" for test, results in report["tests"].items())
    lines.extend(f"- Warning: {warning}" for warning in dict.fromkeys(report["warnings"]))
    lines.extend(["", "## Attachments", ""])
    lines.extend(f"- [{item['file']}]({item['file']}) ({item['bytes']} bytes)" for item in report["files"])
    summary = "\n".join(lines) + "\n"
    if len(summary.encode()) > SUMMARY_RESERVE:
        raise EvidenceError("Evidence summary exceeded reserved size")
    (output / "summary.md").write_text(summary, encoding="utf-8")
    print(summary)
    if report["status"] != "exported":
        print("::warning::iOS UI evidence is incomplete; inspect the evidence summary and original xcresult")
    if os.environ.get("GITHUB_STEP_SUMMARY"):
        with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as stream:
            stream.write(summary)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--result-bundle", required=True, type=Path)
    parser.add_argument("--output-dir", required=True, type=Path)
    parser.add_argument("--picker-container", type=Path)
    args = parser.parse_args()
    # Refuse reused output so stale files cannot evade the artifact byte cap.
    args.output_dir.mkdir(parents=True, exist_ok=False)
    report = export_evidence(args.result_bundle, args.output_dir, picker_container=args.picker_container)
    write_summary(args.output_dir, report)
    return 0 if report["status"] == "exported" else 1


if __name__ == "__main__":
    raise SystemExit(main())
