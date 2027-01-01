"""One external, ordinary-APK/API-36 synthetic-peer acceptance journey.

The caller supplies a build receipt and a fresh dedicated emulator. The CLI
owns its loopback simulator and installs only the isolated ordinary APK on that emulator.
It does not run instrumentation. Unrecognized
accessibility/window/provider output is NOT EXERCISED, never inferred success.
All selectors are ordinary exported English labels or platform widget roles.
No app test tags, private app files, OCR, fixed tap coordinates, or UI retries.

Use python -m scripts.validation.android_normal_app_build for a schema-2 local
build receipt. Independently select the exact Git source; a receipt is not
remote build provenance or evidence that a device journey already passed.

Exit codes: 0 automated PASS, 1 FAIL, 2 NOT EXERCISED. Automated PASS still
requires owner review of keyboard pixels in the saved before/after evidence.
It is not final acceptance and never clears the release HOLD. The only proposed
claim is transfer survival across IME/dialog dismissal, followed by completion
after Release. Original crash root cause remains UNKNOWN; no camera claim.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import queue
import re
import shlex
import socket
import struct
import subprocess
import threading
import time
import xml.etree.ElementTree as ET
from collections.abc import Callable
from contextlib import contextmanager
from dataclasses import dataclass
from datetime import datetime
from pathlib import Path
from urllib.parse import unquote
from urllib.request import ProxyHandler, Request, build_opener

from scripts.validation.android_normal_app_build import (
    file_hash,
    fixture_versions,
    private_output,
    source_identity,
)

APP = "dev.openeos.control.debug"
ACTIVITY = "dev.openeos.control.MainActivity"
COMPONENT = f"{APP}/{ACTIVITY}"
DATE = "2000-01-01"
MAX_SECONDS = 300.0
COMMAND_SECONDS = 10.0
TRANSITION_SECONDS = 20.0
PROVIDER_PACKAGES = {"com.android.documentsui", "com.google.android.documentsui"}
# Keep the IME's private editor data and large diagnostic dump on the device.
# pipefail preserves dumpsys errors even when a partial response contains a flag.
IME_VISIBILITY_COMMAND = (
    "sh -o pipefail -c 'dumpsys input_method | "
    """grep -oE "(^|[[:space:]])mInputShown=[[:alnum:]_]+"'"""
)


class NotExercised(Exception):
    """A required prerequisite or observation cannot be established."""


class Failure(Exception):
    """An observed journey contradicts the acceptance requirements."""


OBSERVATION_ERRORS = (
    NotExercised,
    Failure,
    KeyError,
    IndexError,
    TypeError,
    ValueError,
    OSError,
    subprocess.SubprocessError,
)


def require(condition: object, reason: str, error=NotExercised) -> None:
    if not condition:
        raise error(reason)


def sha256(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


@contextmanager
def local_fixture():
    import uvicorn
    from simulator.main import app

    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as listener:
        listener.bind(("127.0.0.1", 0))
        listener.listen()
        server = uvicorn.Server(uvicorn.Config(app, workers=1, access_log=False, log_level="error",
                                               timeout_graceful_shutdown=5))
        worker = threading.Thread(target=server.run, kwargs={"sockets": [listener]}, daemon=True)
        worker.start()
        try:
            deadline = time.monotonic() + 10
            while not server.started and worker.is_alive() and time.monotonic() < deadline:
                time.sleep(0.02)
            require(server.started and worker.is_alive(), "Owned loopback simulator did not start")
            yield listener.getsockname()[1]
        finally:
            server.should_exit = True
            worker.join(10)
            require(not worker.is_alive(), "Owned loopback simulator did not stop", Failure)


class Budget:
    def __init__(self, seconds=MAX_SECONDS, clock=time.monotonic, pause=time.sleep):
        self.clock, self.pause = clock, pause
        self.started = clock()
        self.deadline = self.started + seconds

    def remaining(self, limit=COMMAND_SECONDS) -> float:
        remaining = min(limit, self.deadline - self.clock())
        require(remaining > 0, "Overall driver deadline exhausted", Failure)
        return remaining

    def poll(self, description: str, probe: Callable, seconds=TRANSITION_SECONDS, error=NotExercised):
        original_deadline = self.deadline
        until = min(original_deadline, self.clock() + seconds)
        self.deadline = until  # Commands inside the probe share the transition ceiling.
        try:
            while self.clock() < until:
                result = probe()
                if result:
                    require(self.clock() <= until, f"Timed out waiting for {description}", error)
                    return result
                left = until - self.clock()
                if left > 0:
                    # Backoff only between observed false conditions, never click timing.
                    self.pause(min(0.25, left))
        finally:
            self.deadline = original_deadline
        raise error(f"Timed out waiting for {description}")


@dataclass(frozen=True)
class Rect:
    left: int
    top: int
    right: int
    bottom: int

    @classmethod
    def parse(cls, text: str) -> Rect:
        match = re.fullmatch(r"\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]", text)
        require(match, f"Unsupported bounds: {text!r}")
        return cls(*map(int, match.groups()))

    def intersect(self, other: Rect) -> Rect:
        return Rect(
            max(self.left, other.left),
            max(self.top, other.top),
            min(self.right, other.right),
            min(self.bottom, other.bottom),
        )

    @property
    def valid(self):
        return self.right > self.left and self.bottom > self.top

    @property
    def center(self):
        require(self.valid, "Empty visible target bounds")
        return ((self.left + self.right) // 2, (self.top + self.bottom) // 2)


def window_blocks(dump: str) -> list[str]:
    # dumpsys can repeat whole window descriptions in sibling summary sections.
    blocks: list[list[str]] = []
    depth = None
    for line in dump.splitlines():
        content = line.lstrip(" \t")
        if not content:
            continue
        indent = len(line) - len(content)
        if depth is not None and indent > depth:
            blocks[-1].append(line)
        else:
            depth = None
            if re.fullmatch(r"Window #\d+ Window\{[^}]+\}:\s*", content):
                depth = indent
                blocks.append([line])
    return ["\n".join(lines) for lines in blocks]


def window_frame(block: str) -> Rect:
    # Deliberately support only explicit API-36 frame forms, never parent/display.
    matches = re.findall(r"(?:\bmFrame=|\bframe=)(\[-?\d+,-?\d+\]\[-?\d+,-?\d+\])", block)
    require(len(set(matches)) == 1, "Missing or ambiguous API-36 window frame")
    return Rect.parse(matches[0])


def visible_window(block: str) -> bool:
    return "mHasSurface=true" in block and "isVisible=true" in block and "mViewVisibility=0x0" in block


def installed_base_path(output: str) -> str:
    path = re.fullmatch(r"package:(/data/app/(?:~~[A-Za-z0-9_+=-]+/)?"
                        + re.escape(APP) + r"-[A-Za-z0-9_+=-]+/base\.apk)", output.strip())
    require(path, "Installed APK is split, belongs to another package, or is unreadable")
    return path.group(1)


def focused_window(dump: str, package: str) -> Rect:
    fields = re.findall(r"(?m)^\s*mCurrentFocus=(.*\S)\s*$", dump)
    require(len(fields) == 1, "Missing or ambiguous display focus")
    match = re.fullmatch(r"Window\{([^ }]+) u\d+ ([^}\s]+)\}", fields[0])
    require(match and match.group(2).split("/")[0] == package, f"Foreground window is not verified for {package}")
    blocks = [b for b in window_blocks(dump) if f"Window{{{match.group(1)} " in b.splitlines()[0]]
    require(len(blocks) == 1 and visible_window(blocks[0]), "Focused window visibility is unavailable")
    return window_frame(blocks[0])


def ime_occlusion(block: str, screen: Rect) -> Rect:
    # An IME can have a transparent, near-fullscreen window. Insets are window-relative;
    # WindowState dumps its touchable region in display coordinates. Require agreement.
    frame = window_frame(block)
    full = frame.intersect(screen)
    if frame != full or (frame.left, frame.right, frame.bottom) != (screen.left, screen.right, screen.bottom):
        return full
    content = re.findall(r"\bmGivenContentInsets=(\S*)", block)
    if (
        len(content) != 1
        or re.findall(r"\bmGivenVisibleInsets=(\S*)", block) != content
        or re.findall(r"\bmTouchableInsets=(\S*)", block) != ["3"]
        or re.findall(r"\bmGivenInsetsPending=(\S*)", block) != ["false"]
    ):
        return full
    inset = re.fullmatch(r"\[0,([0-9]{1,6})\]\[0,0\]", content[0])
    if not inset:
        return full
    top = frame.top + int(inset[1])
    expected = f"SkRegion(({frame.left},{top},{frame.right},{frame.bottom}))"
    if top >= frame.bottom or re.findall(r"(?m)^[ \t]*touchable region=(.*)$", block) != [expected]:
        return full
    return Rect(frame.left, top, frame.right, frame.bottom)


def ime_observation(ime: str, windows: str, screen: Rect) -> tuple[bool, Rect | None]:
    values = re.findall(r"\bmInputShown=(true|false)\b", ime)
    require(len(values) == 1, "Unsupported API-36 input-method visibility dump")
    all_windows = window_blocks(windows)
    require(all_windows, "Unsupported API-36 window dump")
    blocks = [b for b in all_windows if "ty=INPUT_METHOD " in b or re.search(r"Window\{[^\n]* InputMethod\}", b)]
    for block in blocks:
        require(
            re.search(r"\bmHasSurface=(true|false)\b", block)
            and re.search(r"\bisVisible=(true|false)\b", block)
            and re.search(r"\bmViewVisibility=0x[0-9a-f]+\b", block),
            "Unsupported API-36 IME window visibility dump",
        )
    visible = [ime_occlusion(b, screen) for b in blocks if visible_window(b)]
    visible = [r for r in visible if r.valid]
    require(len(visible) <= 1, "Ambiguous visible IME windows")
    return values[0] == "true", visible[0] if visible else None


def ime_region(ime: str, windows: str, screen: Rect, *, shown: bool) -> Rect | None:
    input_shown, region = ime_observation(ime, windows, screen)
    if shown:
        require(input_shown and region is not None, "Actual on-screen platform IME is not established")
        return region
    require(not input_shown and region is None, "Platform IME remains visible after Apply", Failure)
    return None


class Tree:
    def __init__(self, xml: str, package: str, window: Rect, occlusion: Rect | None = None, *, observed_at=None):
        try:
            self.root = ET.fromstring(xml)
        except ET.ParseError as exc:
            raise NotExercised("Malformed accessibility XML") from exc
        require(self.root.tag == "hierarchy", "Unsupported accessibility tree root")
        self.package, self.window, self.occlusion = package, window, occlusion
        self.observed_at = time.monotonic() if observed_at is None else observed_at
        self.parents = {child: parent for parent in self.root.iter() for child in parent}

    def eligible(self, node) -> bool:
        if node.get("package") != self.package:
            return False
        while node is not self.root:
            if node.get("enabled") != "true" or node.get("visible-to-user", "true") != "true":
                return False
            node = self.parents.get(node, self.root)
        return True

    def visible_id(self, resource_id):
        return [n for n in self.root.iter("node") if n.get("resource-id") == resource_id and self.eligible(n)]

    def downloads_selected(self):
        if self.package not in PROVIDER_PACKAGES or self.visible_id(f"{self.package}:id/roots_list"):
            return False
        crumbs = self.visible_id(f"{self.package}:id/breadcrumb_text")
        return len(crumbs) == 1 and crumbs[0].get("text") == "Downloads"

    def nodes(self, label: str):
        if self.package in PROVIDER_PACKAGES and label == "Downloads":
            # DocumentsUI keeps both the toolbar and breadcrumb behind the open drawer.
            lists = self.visible_id(f"{self.package}:id/roots_list")
            require(len(lists) <= 1, "Ambiguous document roots list")
            if not lists:
                return []
            titles = [
                n for n in lists[0].iter("node")
                if self.eligible(n) and n.get("resource-id") == "android:id/title" and n.get("text") == label
            ]
            require(len(titles) <= 1, "Ambiguous Downloads root")
            return titles
        return [
            n
            for n in self.root.iter("node")
            if self.eligible(n) and label in {n.get("text"), n.get("content-desc"), n.get("hint")}
        ]

    def has(self, label: str) -> bool:
        return bool(self.nodes(label))

    def target(self, label: str, *, editable=False):
        labels = self.nodes(label)
        if not labels:
            return None
        if editable:
            require(len(labels) == 1, f"Ambiguous live label: {label}")
        owners = {self._target_owner(node, label, editable) for node in labels}
        require(len(owners) == 1, f"Ambiguous live label: {label}")
        return owners.pop()

    def _target_owner(self, node, label, editable):
        while node is not self.root:
            candidates = (
                [n for n in node.iter("node") if self.eligible(n) and n.get("class") == "android.widget.EditText"]
                if editable
                else []
            )
            if editable and candidates:
                require(len(candidates) == 1, f"Ambiguous editable field for {label}")
                return candidates[0]
            if not editable and node.get("clickable") == "true" and self.eligible(node):
                require(
                    node.get("class")
                    in {
                        "android.view.View",
                        "android.widget.Button",
                        "android.widget.ImageButton",
                        "android.widget.RadioButton",
                        "android.widget.TextView",
                        "android.widget.LinearLayout",
                        "android.widget.FrameLayout",
                    },
                    f"Unsupported clickable role for {label}",
                )
                return node
            node = self.parents.get(node, self.root)
        raise NotExercised(f"No uniquely associated {'editable' if editable else 'clickable'} role for {label}")

    def fresh(self):
        return time.monotonic() - self.observed_at <= 5

    def bounds(self, node) -> Rect:
        require(self.fresh(), "Accessibility bounds are stale")
        require(node in self.parents, "Target is not part of the live accessibility tree")
        require(self.eligible(node), "Hidden or disabled target")
        rect = Rect.parse(node.get("bounds", "")).intersect(self.window)
        parent = self.parents.get(node, self.root)
        while parent is not self.root:
            rect = rect.intersect(Rect.parse(parent.get("bounds", "")))
            parent = self.parents.get(parent, self.root)
        if self.occlusion and rect.intersect(self.occlusion).valid:
            # Restrict interaction to the observed region above the keyboard.
            rect = rect.intersect(Rect(self.window.left, self.window.top, self.window.right, self.occlusion.top))
        require(rect.valid, "Target is outside the visible window or hidden by the IME")
        return rect

    def text(self, node):
        return node.get("text", "")


def validate_hold(
    state: dict, gate_id: str, expected: bytes, original_baseline: int, *, finished=False, item_id=None
) -> dict:
    fixture = state["capture_delivery"]
    gate = fixture["original_hold"]
    require(isinstance(gate, dict) and gate["gate_id"] == gate_id, "Controlled request identity changed", Failure)
    require(
        gate["request_id"] == gate_id + "/1" and gate["request_query"] in {"", "kind=main", "type=main"},
        "Missing canonical one-request identity",
        Failure,
    )
    require(
        fixture["representation_get_counts"]["original"] == original_baseline + 1
        and gate["rejected_original_count"] == 0,
        "Extra or missing original request",
        Failure,
    )
    require(
        gate["expected_byte_count"] == len(expected) and gate["expected_sha256"] == sha256(expected),
        "Frozen original changed",
        Failure,
    )
    require(
        gate["prefix_bytes"] == 64 and gate["drip_interval_ms"] == 1000 and gate["max_hold_ms"] == 180000,
        "Controlled original hold constants changed",
        Failure,
    )
    require(
        fixture["representations"]["original"]["byte_count"] == len(expected)
        and fixture["representations"]["original"]["sha256"] == sha256(expected),
        "Fixture representation differs from frozen original",
        Failure,
    )
    stamps = gate["timestamps"]
    require(
        all(stamps.get(key) is None for key in ("cancel_requested", "disconnect_observed", "expired", "stream_error")),
        "Original request cancelled, expired, disconnected, or failed",
        Failure,
    )
    require(
        stamps["request_arrived"] and stamps["headers_asgi_accepted"] and stamps["prefix_asgi_accepted"],
        "Original prefix has no ASGI acceptance evidence",
        Failure,
    )
    require(
        gate["target_path"] == f"/ccapi/ver100/contents/card1/100CANON/{gate['item_id']}"
        and gate["item_id"] in fixture["captured_ids"]
        and (item_id is None or gate["item_id"] == item_id),
        "Held request is not the captured original",
        Failure,
    )
    count = gate["body_bytes_asgi_accepted"]
    require(
        type(count) is int
        and 0 <= count <= len(expected)
        and gate["body_sha256_asgi_accepted"] == sha256(expected[:count]),
        "Accepted prefix differs from frozen original",
        Failure,
    )
    if finished:
        require(
            gate["phase"] == "terminal"
            and gate["outcome"] == "finished"
            and not gate["stream_active"]
            and stamps["release_requested"]
            and stamps["response_finished"]
            and stamps["response_ended"]
            and gate["body_bytes_asgi_accepted"] == len(expected)
            and gate["body_sha256_asgi_accepted"] == sha256(expected),
            "Peer did not finish the exact original after Release",
            Failure,
        )
    else:
        require(
            gate["phase"] == "holding"
            and gate["outcome"] is None
            and gate["stream_active"]
            and 64 <= gate["body_bytes_asgi_accepted"] < len(expected)
            and stamps["release_requested"] is None
            and stamps["response_finished"] is None
            and stamps["response_ended"] is None,
            "Same transfer is no longer held incomplete",
            Failure,
        )
    return gate


def selected_document_uri(permissions: str, uid: str, filename: str, media_id: str) -> str:
    # Require a grant to this APK, not a URI mentioned for another app/provider.
    blocks = re.split(r"(?m)^\s*\*?\s*UID (\d+) holds:\s*$", permissions)
    matches = [blocks[i + 1] for i in range(1, len(blocks) - 1, 2) if blocks[i] == uid]
    require(len(matches) == 1, "Selected-document URI grant for this APK is unavailable")
    uris = set(re.findall(r"content://[^\s}\]]+", matches[0]))
    allowed = {
        f"content://com.android.externalstorage.documents/document/primary:Download/{filename}",
        f"content://com.android.providers.downloads.documents/document/raw:/storage/emulated/0/Download/{filename}",
        f"content://com.android.providers.downloads.documents/document/msf:{media_id}",
    }
    matched = [uri for uri in uris if unquote(uri) in allowed]
    require(len(matched) == 1, "Selected provider URI cannot be bound to the exact Downloads file")
    return matched[0]


def validate_identity_manifest(identity: dict, source: dict) -> None:
    require(identity.get("schema") == 2, "Use a local schema-2 build receipt")
    require(identity["app_commit"] == source["app_commit"], "Wrong accepted app source")
    require(identity["app_tree"] == source["app_tree"], "Wrong accepted app tree")
    digests = ("dependency_inputs_sha256", "fixture_sha256", "apk_sha256", "apk_signer_sha256",
               "expected_original_sha256")
    for key in digests:
        require(
            isinstance(identity[key], str) and re.fullmatch(r"[0-9a-f]{64}", identity[key]), f"Missing identity {key}"
        )
    for key in ("simulator_dependencies", "build_tools"):
        require(
            isinstance(identity[key], dict)
            and identity[key]
            and all(isinstance(k, str) and k and isinstance(v, str) and v.strip() for k, v in identity[key].items()),
            f"Missing identity {key}",
        )
    require(isinstance(identity["build_command"], str) and identity["build_command"].strip(), "Missing build command")
    require(
        identity["version_name"] == source["version_name"] and identity["version_code"] == source["version_code"],
        "Version differs from selected source",
    )


def has_crash_evidence(app_logs: str, system_logs: str) -> bool:
    # ANRs are normally reported by system_server, outside the original app PID.
    return bool(
        re.search(r"FATAL EXCEPTION|ANR in " + re.escape(APP) + r"\b", app_logs)
        or re.search(r"(?:ANR in |Process:\s*)" + re.escape(APP) + r"(?=[,\s/}]|$)", system_logs)
    )


class Driver:
    def __init__(self, args, budget=None):
        self.args, self.budget = args, budget or Budget(MAX_SECONDS - 25)
        require(re.fullmatch(r"emulator-[0-9]{4,5}", args.serial), "Explicit emulator serial required")
        require(re.fullmatch(r"OpenEOSMediaAcceptance[a-f0-9]{32}", args.avd_name),
                "Use a dedicated AVD with a fresh random run ID in its name")
        require(1024 <= args.peer_port <= 65535, "Invalid loopback peer port")
        self.transport_id = None
        self.output = args.output_dir
        private_output(self.output)
        self.stage, self.gate_id, self.recorder, self.remote_pid = "identity", None, None, None
        self.screen = None
        self.pid = None
        self.uid = None
        self.log_start = None
        self.hold_deadline = None
        require(245 <= args.expected_original.stat().st_size <= 8 * 1024 * 1024, "Unexpected reference original size")
        self.expected = args.expected_original.read_bytes()
        require(245 <= len(self.expected) <= 8 * 1024 * 1024, "Unexpected reference original size")
        self.result = {
            "schema": 1,
            "outcome": "NOT EXERCISED",
            "stage": self.stage,
            "reason": "Journey not completed",
            "claim": None,
            "original_root_cause": "UNKNOWN",
            "physical_camera": False,
            "final_acceptance": False,
            "release_hold": True,
            "visual_review": {
                "status": "PENDING",
                "reviewer": "owner",
                "required": "Interpret keyboard pixels before Apply and dismissal after Apply in PNG/video evidence",
            },
            "app_component": COMPONENT,
            "api": 36,
            "milestones": {},
            "cleanup": {},
        }

    def write(self, name, data):
        path = self.output / name
        if isinstance(data, bytes):
            path.write_bytes(data)
        elif isinstance(data, str):
            path.write_text(data, encoding="utf-8")
        else:
            path.write_text(json.dumps(data, indent=2, sort_keys=True) + "\n", encoding="utf-8")

    def command_label(self, args: list[str]) -> str:
        # Do not log executable paths, device selectors, input text or URI arguments.
        if args[0] != self.args.adb:
            return {self.args.aapt: "aapt", self.args.apksigner: "apksigner"}.get(args[0], "tool")
        op = args[3:] if len(args) > 1 and args[1] in ("-t", "-s") else args[1:]
        if op == ["shell", IME_VISIBILITY_COMMAND]:
            return "adb shell IME visibility"
        for prefix in (
            "shell am start", "shell dumpsys window",
            "shell input", "shell pidof", "exec-out uiautomator dump", "exec-out screencap",
            "exec-out cat", "install", "devices", "emu avd name",
        ):
            words = prefix.split()
            if op[:len(words)] == words:
                return f"adb {prefix}"
        return "adb"

    def command(self, args: list[str], *, cap=8 * 1024 * 1024, timeout=COMMAND_SECONDS) -> bytes:
        label = self.command_label(args)
        limit = self.budget.remaining(timeout)
        try:
            completed = subprocess.run(args, capture_output=True, timeout=limit, check=False)
        except subprocess.TimeoutExpired:
            raise NotExercised(f"Command timed out after {limit:.1f}s: {label}") from None
        except OSError:
            raise NotExercised(f"Command unavailable: {label}") from None
        require(completed.returncode == 0, f"Command failed: {label}; exit={completed.returncode}")
        require(len(completed.stdout) <= cap, f"Command evidence exceeded bounded size: {label}")
        return completed.stdout

    def bind_target(self):
        self.transport_id = None
        def current_id():
            rows = self.command([self.args.adb, "devices", "-l"]).decode().splitlines()
            ids = [match.group(1) for row in rows if (match := re.fullmatch(
                re.escape(self.args.serial) + r"\s+device\s+.*?\btransport_id:([1-9]\d*)\s*", row))]
            require(len(ids) == 1, "Selected emulator transport unavailable or ambiguous")
            return ids[0]

        target = current_id()
        reply = self.command([self.args.adb, "-s", self.args.serial, "emu", "avd", "name"])
        name = reply.replace(b"\r\r\n", b"\n").decode().splitlines()
        require(name == [self.args.avd_name, "OK"] and target == current_id(), "Emulator ownership mismatch")
        self.transport_id = target

    def adb_args(self, *args):
        require(self.transport_id is not None, "No verified emulator transport")
        return [self.args.adb, "-t", self.transport_id, *args]

    def adb(self, *args) -> str:
        return self.command(self.adb_args(*args)).decode("utf-8", errors="strict")

    def peer(self, path="/ccapi/test/state", body=None, *, post=False):
        request = Request(
            f"http://127.0.0.1:{self.args.peer_port}" + path,
            data=json.dumps(body).encode() if body is not None else None,
            method="POST" if post else "GET",
            headers={"Content-Type": "application/json"},
        )
        try:
            with build_opener(ProxyHandler({})).open(request, timeout=self.budget.remaining(5)) as response:
                data = response.read(1024 * 1024 + 1)
            require(len(data) <= 1024 * 1024, "Peer evidence exceeded bounded size")
            return json.loads(data)
        except (OSError, ValueError) as exc:
            raise NotExercised(f"Peer observation unavailable: {path}") from exc

    @contextmanager
    def picker_geometry_sample(self, package, windows, ime=None):
        try:
            yield
        except (NotExercised, Failure):
            if (self.stage == "create-document" and package in PROVIDER_PACKAGES
                    and "rejected_picker_sample" not in self.result):
                self.result["rejected_picker_sample"] = package
                try:
                    self.write("rejected-picker-geometry.json", {
                        "expected_package": package, "stage": self.stage, "windows": windows,
                        "input_shown": None if ime is None else re.findall(r"\bmInputShown=(true|false)\b", ime),
                    })
                except OSError:
                    self.result["picker_sample_write_failed"] = True
            raise

    def snapshot(self, package=APP, *, first_fullscreen=False):
        # Window transitions can yield no hierarchy even with a successful adb exit.
        # Discard that sample, never replay an input or combine fragments across frames.
        for _ in range(2):
            self.check_deadline()
            raw = self.adb("exec-out", "uiautomator", "dump", "/dev/tty")
            observed_at = time.monotonic()
            start, end = raw.find("<?xml"), raw.rfind("</hierarchy>")
            if start >= 0 and end >= start:
                xml = raw[start : end + len("</hierarchy>")]
                break
            self.result["incomplete_hierarchy_reads"] = self.result.get("incomplete_hierarchy_reads", 0) + 1
        else:
            raise NotExercised("Accessibility dump has no complete hierarchy")
        windows = self.adb("shell", "dumpsys", "window", "windows")
        if "mCurrentFocus=" not in windows:
            display = self.adb("shell", "dumpsys", "window", "displays")
            focus = [line.strip() for line in display.splitlines() if line.strip().startswith("mCurrentFocus=")]
            windows = "\n".join([*focus, windows])
        if first_fullscreen and re.search(r"mCurrentFocus=Window\{\S+ u\d+ ImmersiveModeConfirmation\}", windows):
            region = focused_window(windows, "ImmersiveModeConfirmation").intersect(self.screen)
            if "fullscreen_hint_acknowledged" not in self.result:
                system = Tree(xml, "com.android.systemui", region, observed_at=observed_at)
                button = system.target("Got it")
                require(system.has("Viewing full screen") and button is not None
                        and button.get("class") == "android.widget.Button", "Unrecognized fullscreen confirmation")
                x, y = system.bounds(button).center
                self.adb("shell", "input", "tap", str(x), str(y))
                self.result["fullscreen_hint_acknowledged"] = True
            return None
        with self.picker_geometry_sample(package, windows):
            window = focused_window(windows, package).intersect(self.screen)
        tree = Tree(xml, package, window, observed_at=observed_at)
        require(any(tree.eligible(n) for n in tree.root.iter("node")), "Foreground package has no exported nodes")
        return tree, xml, windows

    def check_deadline(self):
        self.budget.remaining()
        if self.hold_deadline is not None:
            require(
                time.monotonic() < self.hold_deadline, "120-second held-transfer interaction budget exhausted", Failure
            )

    def wait_label(self, label, package=APP, *, error=NotExercised):
        def observe():
            snap = self.snapshot(package)
            return snap if snap and snap[0].has(label) else None

        return self.budget.poll(label, observe, error=error)

    def wait_document_picker(self):
        def observe():
            activity = self.adb("shell", "dumpsys", "activity", "top")
            # Other tasks (e.g. the launcher) can be included in the same dump.
            blocks = re.split(r"(?m)^[ \t]*ACTIVITY[ \t]+", activity)[1:]
            component = r"[^/\s]+/(?:com\.android\.documentsui)?\.(?:picker\.PickActivity|DocumentsActivity)\s"
            pickers = [block for block in blocks if re.match(component, block)]
            if not pickers:
                return None
            require(len(pickers) == 1, "Platform document picker package is ambiguous")
            package = pickers[0].split("/", 1)[0]
            require(package in PROVIDER_PACKAGES, "Unsupported document picker package")
            if not re.search(r"\bandroid\.intent\.action\.CREATE_DOCUMENT\b", pickers[0]):
                return None
            self.write("create-document-activity.txt", activity)
            return package

        return self.budget.poll("platform CreateDocument activity", observe)

    def open_date_filter(self):
        tree = self.milestone("held-before-date", wait_for=f"Downloading {self.filename}")
        if tree.has("Close media preview"):
            require(tree.has(f"Preview of {self.filename}"), "Preview changed during the held transfer")
            self.tap("Close media preview")
        self.start_recording()
        self.tap("Media date range", wait_for="Media date range")

    def touch_frame(self, package, *, wait_for=None, first_fullscreen=False, require_ime_shown=False):
        expired = False

        def observe():
            nonlocal expired
            snap = self.snapshot(package, first_fullscreen=first_fullscreen)
            if not snap or (wait_for is not None and not snap[0].has(wait_for)):
                require(not expired, "Target disappeared after expired accessibility sample")
                return None
            tree, xml, windows = snap
            ime = self.adb("shell", IME_VISIBILITY_COMMAND)
            with self.picker_geometry_sample(package, windows, ime):
                visibility = re.findall(r"\bmInputShown=(true|false)\b", ime)
                require(len(visibility) == 1, "Unsupported input-method visibility before tap")
                require(not require_ime_shown or visibility[0] == "true", "Required visible IME disappeared before tap")
                tree.occlusion = ime_region(ime, windows, self.screen, shown=visibility[0] == "true")
            if not tree.fresh():
                # Discard the entire sample. No gesture has been sent yet.
                require(not expired, "Accessibility bounds are stale")
                expired = True
                self.result["expired_touch_frames"] = self.result.get("expired_touch_frames", 0) + 1
                return None
            return tree, xml

        return self.budget.poll(wait_for or "fresh touch frame", observe)

    def tap(
        self, label, package=APP, *, editable=False, scroll=False, require_ime_shown=False,
        wait_for=None, first_fullscreen=False, verify=None,
    ):
        last_xml = None
        for attempt in range(4 if scroll else 1):
            tree, xml = self.touch_frame(
                package, wait_for=wait_for if attempt == 0 else None,
                first_fullscreen=first_fullscreen, require_ime_shown=require_ime_shown,
            )
            if verify is not None:
                verify(tree)
            node = tree.target(label, editable=editable)
            if node is not None:
                try:
                    bounds = tree.bounds(node)
                except NotExercised:
                    if not scroll:
                        raise
                else:
                    x, y = bounds.center
                    self.check_deadline()
                    self.adb("shell", "input", "tap", str(x), str(y))
                    return
            require(scroll and attempt < 3, f"No visible unique target: {label}")
            require(xml != last_xml, "Dialog scroll did not change the live tree")
            last_xml = xml
            if label == "Save to another folder":
                require(tree.has("Close sheet") and tree.has(self.filename), "Captured media sheet unavailable")
            else:
                require(tree.has("Media date range"), "Date dialog scope unavailable for scroll")
            containers = [n for n in tree.root.iter("node") if tree.eligible(n) and n.get("scrollable") == "true"]
            require(len(containers) == 1, "Ambiguous dialog scroll container")
            area = tree.bounds(containers[0])
            x, _ = area.center
            span = area.bottom - area.top
            require(span >= 80, "No visible dialog scroll space above IME")
            self.check_deadline()
            self.adb(
                "shell",
                "input",
                "swipe",
                str(x),
                str(area.bottom - span // 5),
                str(x),
                str(area.top + span // 5),
                "300",
            )

    def fill(self, label, value, *, package=APP):
        require(re.fullmatch(r"[A-Za-z0-9:/._-]+", value), "Unsafe ordinary input text")
        self.tap(label, package, editable=True, scroll=label in {"From (inclusive)", "To (inclusive)"})
        self.adb("shell", "input", "keycombination", "113", "29")  # Ctrl+A, normal platform input.
        self.adb("shell", "input", "text", value)

        def matches():
            tree, _, windows = self.snapshot(package)
            node = tree.target(label, editable=True)
            entered = node is not None and tree.text(node) == value
            if label in {"From (inclusive)", "To (inclusive)"}:
                # Text and the real platform IME settle within the same 20s transition.
                shown, region = ime_observation(self.adb("shell", IME_VISIBILITY_COMMAND), windows, self.screen)
                return entered and shown and region is not None
            return entered

        self.budget.poll(
            f"entered {label}",
            matches,
            error=Failure if label in {"From (inclusive)", "To (inclusive)"} else NotExercised,
        )

    def wait_ime(self, *, shown: bool, label=None):
        def ready():
            self.check_deadline()
            if label is not None:
                tree, _, windows = self.snapshot()
                label_ready = tree.has(label)
            else:
                windows = self.adb("shell", "dumpsys", "window", "windows")
                label_ready = True
            input_shown, region = ime_observation(self.adb("shell", IME_VISIBILITY_COMMAND), windows, self.screen)
            return label_ready and input_shown == shown and (region is not None) == shown

        # A recognized in-flight frame is not a verdict; malformed evidence still raises.
        self.budget.poll(f"IME {'shown' if shown else 'hidden'}", ready, error=Failure)

    def milestone(self, name, *, package=APP, ime_shown=None, wait_for=None, error=NotExercised):
        if wait_for is None:
            tree, xml, windows = self.snapshot(package)
        else:
            tree, xml, windows = self.wait_label(wait_for, package, error=error)
        ime = self.adb("shell", IME_VISIBILITY_COMMAND)
        region = ime_region(ime, windows, self.screen, shown=ime_shown) if ime_shown is not None else None
        png = self.command(self.adb_args("exec-out", "screencap", "-p"))
        require(
            png.startswith(b"\x89PNG\r\n\x1a\n")
            and len(png) > 100
            and png[12:16] == b"IHDR"
            and png[-12:] == b"\x00\x00\x00\x00IEND\xaeB`\x82",
            "Screenshot evidence is missing or corrupt",
        )
        width, height = struct.unpack(">II", png[16:24])
        require((width, height) == (self.screen.right, self.screen.bottom), "Screenshot geometry changed")
        self.write(name + ".xml", xml)
        self.write(name + "-windows.txt", windows)
        self.write(name + "-ime.txt", ime)
        self.write(name + ".png", png)
        self.result["milestones"][name] = {
            "host_elapsed_ms": round((time.monotonic() - self.budget.started) * 1000),
            "ime_region": list(region.__dict__.values()) if region else None,
        }
        tree.occlusion = region
        return tree

    def identity(self):
        identity = json.loads(self.args.identity.read_text(encoding="utf-8"))
        validate_identity_manifest(identity, source_identity(self.args.source_commit))
        require(sha256(self.expected) == identity["expected_original_sha256"], "Original differs from build receipt")
        require(fixture_versions() == identity["simulator_dependencies"], "Simulator dependency versions changed")
        fixture_path = Path(__file__).resolve().parents[2] / "simulator" / "main.py"
        require(sha256(fixture_path.read_bytes()) == identity["fixture_sha256"], "Fixture source differs from manifest")
        apk_hash = file_hash(self.args.apk)
        require(apk_hash == identity["apk_sha256"], "Input APK differs from manifest")
        badging = self.command([self.args.aapt, "dump", "badging", str(self.args.apk)]).decode()
        require(
            f"package: name='{APP}'" in badging
            and f"launchable-activity: name='{ACTIVITY}'" in badging
            and "application-debuggable" in badging,
            "APK is not the ordinary isolated debug launcher",
        )
        signer = self.command([self.args.apksigner, "verify", "--print-certs", str(self.args.apk)]).decode()
        digests = re.findall(r"Signer #\d+ certificate SHA-256 digest: ([0-9a-f]+)", signer)
        require(digests == [identity["apk_signer_sha256"]], "APK signer differs from manifest")
        self.install_on_fresh_target()
        sizes = re.findall(r"(?:Physical|Override) size: (\d+)x(\d+)", self.adb("shell", "wm", "size"))
        require(sizes, "Display size unavailable")
        self.screen = Rect(0, 0, *map(int, sizes[-1]))
        base_apk = installed_base_path(self.adb("shell", "pm", "path", APP))
        installed_hash = self.adb("shell", "sha256sum", base_apk).split()[0]
        require(installed_hash == apk_hash, "Installed base APK differs from input APK")
        launcher = self.adb(
            "shell",
            "cmd",
            "package",
            "resolve-activity",
            "--brief",
            "-a",
            "android.intent.action.MAIN",
            "-c",
            "android.intent.category.LAUNCHER",
            APP,
        )
        require(COMPONENT in launcher.splitlines(), "Installed launcher differs from expected full component")
        package = self.adb("shell", "dumpsys", "package", APP)
        require(
            APP not in self.adb("shell", "pm", "list", "instrumentation"),
            "An instrumentation target is installed for this APK",
        )
        require(
            f"versionCode={identity['version_code']} " in package
            and f"versionName={identity['version_name']}" in package,
            "Installed version mismatch",
        )
        packages = self.adb("shell", "pm", "list", "packages", "-U", "--user", "current", APP)
        uid = re.fullmatch(r"package:" + re.escape(APP) + r"\s+uid:(\d+)", packages.strip())
        require(uid, "APK UID unavailable for current user")
        self.uid = uid.group(1)
        settings = {}
        for key in ("window_animation_scale", "transition_animation_scale", "animator_duration_scale"):
            value = self.adb("shell", "settings", "get", "global", key).strip()
            require(value == "1.0" or value == "1", f"Normal animation scale required: {key}={value}")
            settings[key] = value
        settings["show_ime_with_hard_keyboard"] = self.adb(
            "shell", "settings", "get", "secure", "show_ime_with_hard_keyboard"
        ).strip()
        settings["default_input_method"] = self.adb(
            "shell", "settings", "get", "secure", "default_input_method"
        ).strip()
        require(settings["default_input_method"] not in {"", "null"}, "Platform IME unavailable")
        identity.update(
            {
                "driver_sha256": sha256(Path(__file__).read_bytes()),
                "source_provenance": "local ordinary APK build receipt",
                "installed_apk_sha256": installed_hash,
                "display": sizes[-1],
                "density": self.adb("shell", "wm", "density").strip(),
                "fingerprint": self.adb("shell", "getprop", "ro.build.fingerprint").strip(),
                "configuration": self.adb("shell", "am", "get-config").splitlines()[0],
                "timezone": self.adb("shell", "getprop", "persist.sys.timezone").strip(),
                "adb_version": self.adb("version").strip(),
                "settings": settings,
            }
        )
        require(re.match(r"^config: (?:mcc\d+-)?(?:mnc\d+-)?en(?:-|$)", identity["configuration"]),
                "Only a verified primary English configuration is supported")
        self.write("identity.json", identity)
        self.start_log_window()
        self.adb(
            "shell",
            "am",
            "start",
            "-W",
            "-a",
            "android.intent.action.MAIN",
            "-c",
            "android.intent.category.LAUNCHER",
            "-n",
            COMPONENT,
        )
        self.wait_label("HTTP")
        self.pid = self.adb("shell", "pidof", APP).strip()
        require(re.fullmatch(r"\d+", self.pid), "Ordinary app PID unavailable")

    def install_on_fresh_target(self):
        self.bind_target()
        require(self.adb("shell", "getprop", "ro.build.version.sdk").strip() == "36", "Requires API 36")
        require(self.adb("shell", "getprop", "ro.kernel.qemu").strip() == "1", "Requires an ephemeral emulator")
        packages = self.adb("shell", "pm", "list", "packages").splitlines()
        require("package:android" in packages and "package:dev.openeos.control" not in packages
                and f"package:{APP}" not in packages and not self.downloads(), "Not a clean acceptance AVD")
        installed = self.command(self.adb_args("install", str(self.args.apk)), timeout=90)
        require("Success" in installed.decode().splitlines(), "Ordinary APK installation not confirmed")

    def start_log_window(self):
        # adb shell joins arguments remotely; keep this date format space-free.
        raw = self.adb("shell", "date", "+%m-%dT%H:%M:%S.000").strip()
        require(re.fullmatch(r"\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.000", raw), "Device log time boundary unavailable")
        self.log_start = raw.replace("T", " ")
        self.result["log_slice"] = {
            "device_start": self.log_start,
            "system_tags": ["ActivityManager", "ActivityTaskManager", "AndroidRuntime"],
        }

    def downloads(self):
        text = self.adb("shell", "ls", "-1A", "/sdcard/Download")
        return text.splitlines()

    def start_recording(self):
        self.remote_video = "/sdcard/eos-normal-app-acceptance.mp4"
        require(
            not self.adb(
                "shell", "find", "/sdcard", "-maxdepth", "1", "-name", "eos-normal-app-acceptance.mp4"
            ).strip(),
            "Recording destination already exists",
        )
        command = f"echo $$; exec screenrecord --time-limit 180 {self.remote_video}"
        self.recorder = subprocess.Popen(
            self.adb_args("shell", "sh", "-c", shlex.quote(command)),
            stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL,
        )
        # Windows select() cannot wait on an adb stdout pipe. Cleanup reaps the
        # owned process even if the PID line never arrives.
        first_line = queue.Queue(maxsize=1)
        stream = self.recorder.stdout
        threading.Thread(target=lambda: first_line.put(stream.readline(32)), daemon=True).start()
        try:
            pid = first_line.get(timeout=self.budget.remaining(5)).decode().strip()
        except queue.Empty as exc:
            raise NotExercised("Recording process identity unavailable") from exc
        require(re.fullmatch(r"\d+", pid), "Recording PID could not be verified")
        self.remote_pid = pid
        self.write(
            "before-date-logcat.txt",
            self.adb("logcat", "-d", "-T", self.log_start, "--pid", self.pid, "-v", "threadtime"),
        )

    def held(self):
        return validate_hold(self.peer(), self.gate_id, self.expected, self.original_baseline, item_id=self.filename)

    def verify_download_selection(self, tree):
        require(tree.downloads_selected(), "Selected Downloads directory has no live breadcrumb")
        edits = [n for n in tree.root.iter("node") if tree.eligible(n) and n.get("class") == "android.widget.EditText"]
        require(
            len(edits) == 1 and edits[0].get("text") == self.filename,
            "CreateDocument filename differs from captured JPEG",
        )
        save_labels = [label for label in ("Save", "SAVE") if tree.has(label)]
        require(len(save_labels) == 1, "Platform picker has no unique Save control")
        return save_labels[0]

    @staticmethod
    def verify_date_fields(tree):
        require(tree.has("Media date range"), "Date dialog is not observed before Apply")
        for label in ("From (inclusive)", "To (inclusive)"):
            node = tree.target(label, editable=True)
            require(
                node is not None and tree.text(node) == DATE,
                "Both date fields must be observed immediately before Apply",
            )

    def journey(self):
        self.identity()
        self.stage = "connect-and-capture"
        initial = self.peer()
        require(
            not initial["capture_delivery"]["captured_ids"]
            and initial["capture_delivery"].get("original_hold") is None,
            "Fixture is not fresh; refusing reset or reuse",
        )
        require(not self.downloads(), "Ephemeral Downloads destination is not empty")
        fixture = self.peer("/ccapi/test/capture-delivery", {"enabled": True}, post=True)
        require(
            fixture["original_delay_ms"] == 0 and fixture["original_failures"] == 0,
            "Fixture original has another delay/failure configured",
        )
        self.original_baseline = fixture["representation_get_counts"]["original"]
        require(self.original_baseline == 0, "Fixture already observed an original request")
        self.tap("Recent downloads")
        self.tap("Close", wait_for="No worklists or download records to show.")
        # Compose does not expose a click on the already-selected default HTTP tab.
        # Explicitly select the direct preset so the emulator host is not auto-detected as simulator mode.
        self.tap("HTTPS")
        self.tap("HTTP")
        self.fill("Camera URL", f"http://10.0.2.2:{self.args.peer_port}")
        self.adb("shell", "input", "keyevent", "KEYCODE_BACK")
        self.tap("Connect")
        self.tap("Capture photo", wait_for="Capture photo", first_fullscreen=True)

        def captured():
            state = self.peer()
            ids = state["capture_delivery"]["captured_ids"]
            require(len(ids) <= 1, "More than one capture occurred", Failure)
            return state if len(ids) == 1 else None

        capture = self.budget.poll("one Canon capture", captured)
        self.filename = capture["capture_delivery"]["captured_ids"][0]
        require(re.fullmatch(r"SIM_\d{4}\.JPG", self.filename), "Unexpected synthetic capture filename")
        require(
            len(capture["canonical"]["shutter_af_requests"]) == len(initial["canonical"]["shutter_af_requests"]) + 1,
            "Ordinary Canon shutter route was not observed",
            Failure,
        )
        info = self.peer(f"/ccapi/ver100/contents/card1/100CANON/{self.filename}?kind=info")
        stamp = datetime.fromisoformat(info["lastmodifieddate"])
        require(stamp.year > 2001, "Capture date cannot be proven outside the fixed filter")
        self.result["capture"] = {
            "filename": self.filename,
            "camera_timestamp": stamp.isoformat(),
            "applied_start": DATE,
            "applied_end": DATE,
        }
        self.tap("More actions")
        self.tap("Camera media", wait_for="Camera media")
        self.tap(f"Preview {self.filename}", wait_for=f"Preview {self.filename}")
        preview = self.milestone("preview", wait_for=f"Actions for {self.filename}")
        require(
            preview.has("Close media preview") and preview.has(f"Preview of {self.filename}"),
            "The exact captured JPEG preview has not been observed",
        )
        self.tap(f"Actions for {self.filename}")
        self.stage = "save-original-menu"
        self.tap("Save to another folder", wait_for="Close sheet", scroll=True)
        self.stage = "create-document"
        picker = self.wait_document_picker()
        self.tap("Show roots", picker, wait_for="Show roots")
        self.tap("Downloads", picker, wait_for="Downloads")
        tree = self.milestone("selected-downloads", package=picker)
        save_label = self.verify_download_selection(tree)
        gate = self.peer("/ccapi/test/capture-delivery/original-hold", {"item_id": self.filename}, post=True)
        self.gate_id = gate["gate_id"]
        require(re.fullmatch(r"[0-9a-f-]{36}", self.gate_id), "Invalid gate identity")
        require(
            gate["expected_byte_count"] == len(self.expected)
            and gate["expected_sha256"] == sha256(self.expected)
            and fixture["representations"]["original"]["byte_count"] == len(self.expected)
            and fixture["representations"]["original"]["sha256"] == sha256(self.expected),
            "Frozen reference bytes do not match the armed original",
        )
        self.write("armed-original.json", gate)
        # Start conservatively before picker confirmation, never after observing an old prefix.
        self.hold_deadline = time.monotonic() + 120
        self.tap(save_label, picker, verify=self.verify_download_selection)
        self.stage = "held-transfer"

        def holding():
            state = self.peer()
            gate = state["capture_delivery"]["original_hold"]
            if gate["phase"] in {"armed", "starting"}:
                return None
            return validate_hold(state, self.gate_id, self.expected, self.original_baseline, item_id=self.filename)

        gate = self.budget.poll("one held original after prefix", holding, error=Failure)
        self.open_date_filter()
        self.wait_label("From (inclusive)")
        self.fill("From (inclusive)", DATE)
        self.fill("To (inclusive)", DATE)
        self.stage = "visible-ime-before-apply"
        # Scroll only to reveal Apply; do not activate it until all witnesses exist.
        self.reveal_apply()
        tree = self.milestone("before-apply", ime_shown=True)
        self.verify_date_fields(tree)
        apply = tree.target("Apply")
        require(apply is not None, "Unique Apply target is unavailable immediately before Apply")
        tree.bounds(apply)
        self.write("held-before-apply.json", self.held())
        self.tap("Apply", require_ime_shown=True, verify=self.verify_date_fields)
        self.stage = "dismissal-while-held"
        self.wait_ime(shown=False, label=f"Media date: {DATE} to {DATE}")
        tree = self.milestone("after-apply", ime_shown=False)
        require(
            not tree.has("From (inclusive)") and not tree.has("To (inclusive)") and not tree.has("Apply"),
            "Date dialog did not dismiss",
            Failure,
        )
        require(
            tree.has(f"Downloading {self.filename}")
            and not tree.has(f"Preview {self.filename}")
            and not tree.has(f"Actions for {self.filename}"),
            "Active file remains in the filtered gallery or saving state vanished",
            Failure,
        )
        summaries = [n.get("text", "") for n in tree.root.iter("node") if tree.eligible(n)]
        require(
            any(
                re.fullmatch(r"0 of [1-9]\d* loaded items · \d+ missing or invalid dates excluded", t)
                for t in summaries
            ),
            "Zero matching loaded items cannot be established",
        )
        self.write("held-after-apply.json", self.held())
        require(self.adb("shell", "pidof", APP).strip() == self.pid, "Ordinary app process restarted", Failure)
        self.check_deadline()
        self.peer(f"/ccapi/test/capture-delivery/original-hold/{self.gate_id}/release", post=True)
        self.hold_deadline = None
        self.stage = "release-and-destination"
        # This deadline applies to every command, history check, and byte verification.
        self.budget.deadline = min(self.budget.deadline, time.monotonic() + 30)

        def finished():
            state = self.peer()
            gate = state["capture_delivery"]["original_hold"]
            if gate["phase"] in {"holding", "releasing"}:
                return None
            return validate_hold(
                state, self.gate_id, self.expected, self.original_baseline, finished=True, item_id=self.filename
            )

        self.write("finished-original.json", self.budget.poll("peer response finished", finished, error=Failure))
        self.milestone("saved", wait_for=f"Saved {self.filename}", error=Failure)
        self.tap("Recent downloads")
        tree = self.milestone("completed-history", wait_for="Completed", error=Failure)
        for label in (self.filename, "Completed", "Destination: Selected file"):
            require(
                len(tree.nodes(label)) == 1,
                "Exactly one matching completed document-history entry is required",
                Failure,
            )
        require(
            not any(
                tree.has(t)
                for t in (
                    "Failed",
                    "Cancelled",
                    "In progress",
                    "Result unconfirmed",
                    "Queued; no confirmed attempt",
                    "Destination: Gallery",
                    "Destination: Selected folder",
                )
            ),
            "History has an unexpected result or destination",
            Failure,
        )
        texts = "\n".join(n.get("text", "") for n in tree.root.iter("node"))
        require(
            not any(
                t in texts
                for t in (
                    "An incomplete download may remain",
                    "could not be read",
                    "could not be saved",
                    "unavailable in this app session",
                )
            ),
            "History or cleanup warning present",
            Failure,
        )
        self.verify_destination()
        require(self.adb("shell", "pidof", APP).strip() == self.pid, "Ordinary app process restarted", Failure)
        self.write(
            "final-original.json",
            validate_hold(
                self.peer(), self.gate_id, self.expected, self.original_baseline, finished=True, item_id=self.filename
            ),
        )

    def reveal_apply(self):
        # Same bounded scrolling as tap, but never issue the Apply tap here.
        previous = None
        for _ in range(4):
            tree, xml = self.touch_frame(APP, require_ime_shown=True)
            require(tree.has("Media date range"), "Date dialog no longer present")
            target = tree.target("Apply")
            if target is not None:
                try:
                    tree.bounds(target)
                    return
                except NotExercised:
                    pass
            require(xml != previous, "Date-dialog scroll made no observed progress")
            previous = xml
            nodes = [n for n in tree.root.iter("node") if tree.eligible(n) and n.get("scrollable") == "true"]
            require(len(nodes) == 1, "Cannot identify one live date-dialog scroll region")
            area = tree.bounds(nodes[0])
            span = area.bottom - area.top
            require(span >= 80, "No usable scroll region above IME")
            self.check_deadline()
            self.adb(
                "shell",
                "input",
                "swipe",
                str(area.center[0]),
                str(area.bottom - span // 5),
                str(area.center[0]),
                str(area.top + span // 5),
                "300",
            )
        raise NotExercised("Apply cannot be revealed above the visible IME")

    def verify_destination(self):
        require(self.downloads() == [self.filename], "Downloads contains duplicate or partial scenario output", Failure)
        query = self.adb(
            "shell",
            "content",
            "query",
            "--uri",
            "content://media/external/file",
            "--projection",
            "_id:_display_name:relative_path:_size:is_pending",
            "--where",
            shlex.quote(f"_display_name='{self.filename}'"),
        )
        self.write("destination-provider-row.txt", query)
        rows = [line for line in query.splitlines() if line.startswith("Row:")]
        require(len(rows) == 1, "Selected destination has no unique externally readable provider row")
        fields = dict(re.findall(r"\b(_id|_display_name|relative_path|_size|is_pending)=([^,\n]+)", rows[0]))
        require(
            re.fullmatch(r"\d+", fields.get("_id", ""))
            and fields.get("_display_name") == self.filename
            and fields.get("relative_path") == "Download/"
            and fields.get("_size") == str(len(self.expected))
            and fields.get("is_pending") == "0",
            "Provider destination differs, is partial, or is still pending",
            Failure,
        )
        permissions = self.adb("shell", "dumpsys", "activity", "permissions")
        uri = selected_document_uri(permissions, self.uid, self.filename, fields["_id"])
        self.write("destination-uri-grants.txt", permissions)
        data = self.command(self.adb_args("exec-out", "cat", f"/sdcard/Download/{self.filename}"))
        require(data == self.expected, "Selected destination bytes differ from frozen original", Failure)
        self.write("selected-document.jpg", data)
        self.result["destination"] = {
            "uri": uri,
            "path": f"/sdcard/Download/{self.filename}",
            "byte_count": len(data),
            "sha256": sha256(data),
            "byte_equal": True,
        }

    def cleanup(self):
        # Independent short reserve. Cleanup cannot turn a failed journey into PASS.
        self.budget = Budget(25)
        self.hold_deadline = None
        if self.gate_id:
            try:
                snapshot = self.peer()
                state = snapshot["capture_delivery"]["original_hold"]
                require(state and state["gate_id"] == self.gate_id, "Cleanup gate identity changed", Failure)
                if state["outcome"] == "finished":
                    validate_hold(
                        snapshot,
                        self.gate_id,
                        self.expected,
                        self.original_baseline,
                        finished=True,
                        item_id=self.filename,
                    )
                if state and state["outcome"] != "finished" and state["phase"] != "terminal":
                    self.peer(f"/ccapi/test/capture-delivery/original-hold/{self.gate_id}/cancel", post=True)
                    self.budget.poll(
                        "controlled response cleanup",
                        lambda: not self.peer()["capture_delivery"]["original_hold"]["stream_active"],
                        seconds=5,
                    )
                self.write("cleanup-original.json", self.peer()["capture_delivery"]["original_hold"])
                if state and state["outcome"] != "finished":
                    tree, xml, _ = self.snapshot()
                    self.write("cleanup-app.xml", xml)
                    self.result["cleanup"]["apk_failure_observed"] = any(
                        "Could not save the original:" in n.get("text", "") or n.get("text") == "Download cancelled."
                        for n in tree.root.iter("node")
                    )
                    self.result["cleanup"]["remaining_downloads"] = self.downloads()
            except OBSERVATION_ERRORS as exc:
                self.result["cleanup"]["peer"] = str(exc)
        if self.recorder:
            try:
                if self.remote_pid:
                    command = self.adb("shell", "cat", f"/proc/{self.remote_pid}/cmdline")
                    require(
                        "screenrecord" in command and self.remote_video in command,
                        "Recording process ownership no longer matches",
                    )
                    self.adb("shell", "kill", "-INT", self.remote_pid)
                self.recorder.wait(timeout=self.budget.remaining(5))
                self.adb("pull", self.remote_video, str(self.output / "ime-journey.mp4"))
                require((self.output / "ime-journey.mp4").stat().st_size > 100, "Recording file is empty")
                self.result["cleanup"]["recording"] = "stopped and pulled"
            except OBSERVATION_ERRORS as exc:
                self.result["cleanup"]["recording"] = str(exc)
            finally:
                if self.recorder.poll() is None:
                    self.recorder.terminate()
                    try:
                        self.recorder.wait(timeout=2)
                    except subprocess.TimeoutExpired:
                        self.recorder.kill()
                        self.recorder.wait(timeout=2)
        if self.pid or self.log_start:
            try:
                require(self.log_start, "Bounded device log start is unavailable")
                logs = ""
                if self.pid:
                    logs = self.adb("logcat", "-d", "-T", self.log_start, "--pid", self.pid, "-v", "threadtime")
                    self.write("app-logcat.txt", logs)
                else:
                    self.result["cleanup"]["app_logcat"] = "App PID unavailable"
                system_logs = self.adb(
                    "logcat",
                    "-d",
                    "-T",
                    self.log_start,
                    "-v",
                    "threadtime",
                    "ActivityManager:I",
                    "ActivityTaskManager:I",
                    "AndroidRuntime:E",
                    "*:S",
                )
                self.write("system-logcat.txt", system_logs)
                self.result["cleanup"]["logcat"] = "bounded app and system slices saved"
                if has_crash_evidence(logs, system_logs):
                    self.result.update(outcome="FAIL", reason="Crash or ANR in app/system log evidence")
            except OBSERVATION_ERRORS as exc:
                self.result["cleanup"]["logcat"] = str(exc)

    def run(self):
        try:
            self.journey()
            self.result.update(
                outcome="PASS",
                reason="Automated journey observations passed; owner visual review pending",
                claim=("Same held transfer survived machine-observed IME/dialog dismissal "
                       "and completed after explicit Release"),
            )
        except Failure as exc:
            self.result.update(outcome="FAIL", reason=str(exc))
        except OBSERVATION_ERRORS as exc:
            self.result.update(outcome="NOT EXERCISED", reason=f"{type(exc).__name__}: {exc}")
        finally:
            self.result["stage"] = self.stage
            if self.screen and self.result["outcome"] != "PASS":
                try:
                    self.milestone("last-observed")
                except OBSERVATION_ERRORS as exc:
                    self.result["last_observation_gap"] = str(exc)
            try:
                self.cleanup()
            except OBSERVATION_ERRORS as exc:
                self.result["cleanup"]["driver"] = f"{type(exc).__name__}: {exc}"
            expected_cleanup = {"recording": "stopped and pulled", "logcat": "bounded app and system slices saved"}
            required = {
                "identity.json",
                "armed-original.json",
                "held-before-apply.json",
                "held-after-apply.json",
                "final-original.json",
                "before-apply.png",
                "after-apply.png",
                "ime-journey.mp4",
                "app-logcat.txt",
                "system-logcat.txt",
                "selected-document.jpg",
                "destination-uri-grants.txt",
            }
            available = {p.name for p in self.output.iterdir() if p.is_file()}
            if self.result["outcome"] == "PASS" and (
                self.result["cleanup"] != expected_cleanup or not required <= available
            ):
                self.result.update(
                    outcome="NOT EXERCISED",
                    reason="Required final evidence or owned-process cleanup unavailable",
                    claim=None,
                )
            if self.result["outcome"] != "PASS":
                self.result["claim"] = None
            files = {
                p.name: {"bytes": p.stat().st_size, "sha256": file_hash(p)}
                for p in sorted(self.output.iterdir())
                if p.is_file() and p.name != "result.json"
            }
            self.result["evidence"] = files
            self.result["evidence_manifest_sha256"] = sha256(json.dumps(files, sort_keys=True).encode())
        return {"PASS": 0, "FAIL": 1, "NOT EXERCISED": 2}[self.result["outcome"]]


def run_with_fixture(args):
    driver = None
    try:
        with local_fixture() as port:
            args.peer_port = port
            driver = Driver(args)
            status = driver.run()
    except Failure as exc:
        if driver is None:
            raise NotExercised(str(exc)) from exc
        driver.result.update(outcome="FAIL", reason=str(exc), claim=None)
        status = 1
    driver.write("result.json", driver.result)
    return status


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apk", required=True, type=Path)
    parser.add_argument("--identity", required=True, type=Path)
    parser.add_argument("--expected-original", required=True, type=Path)
    parser.add_argument("--output-dir", required=True, type=Path)
    parser.add_argument("--source-commit", required=True)
    parser.add_argument("--serial", required=True, help="Explicit emulator serial; never targets a physical phone")
    parser.add_argument("--avd-name", required=True, help="Fresh AVD: OpenEOSMediaAcceptance plus 32 random hex digits")
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--aapt", default="aapt")
    parser.add_argument("--apksigner", default="apksigner")
    args = parser.parse_args(argv)
    try:
        return run_with_fixture(args)
    except (NotExercised, OSError, ValueError) as exc:
        parser.exit(2, f"NOT EXERCISED: {exc}\n")


if __name__ == "__main__":
    raise SystemExit(main())
