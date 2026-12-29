from __future__ import annotations

import base64
import json
import mimetypes
import re
import socket
import ssl
import sys
import threading
import time
from collections import deque
from collections.abc import Callable, Iterable, Iterator, Mapping
from contextlib import contextmanager, suppress
from dataclasses import dataclass
from datetime import UTC, datetime
from email.utils import format_datetime, parsedate_to_datetime
from http.client import HTTPConnection, HTTPException, HTTPResponse, HTTPSConnection
from io import BufferedReader, RawIOBase
from pathlib import Path
from typing import BinaryIO, Protocol
from urllib.error import HTTPError, URLError
from urllib.parse import SplitResult, unquote, urlencode, urlsplit, urlunsplit
from urllib.request import HTTPHandler, HTTPRedirectHandler, HTTPSHandler, Request, build_opener, urlopen

from .errors import BridgeError, ConnectionFailureReason, unsupported
from .focus_info import MAX_FOCUS_INFO_BYTES, parse_ccapi_focus_info_packet
from .jpeg_original import MAX_ENCODED_BYTES, InvalidJpegOriginal, validate_http_types
from .liveview_decode import validate_first_jpeg
from .liveview_lifecycle import evaluate as liveview_policy
from .maintenance import observation as maintenance_observation
from .maintenance import require_intent, response_received
from .media_cancellation import MediaCancellation
from .media_folders import camera_folder_fields
from .media_listing import MAX_LIST_SNAPSHOT_ITEMS
from .media_metadata import MIME_ALIASES, declared_media_mime
from .models import (
    BatteryStatus,
    CameraCapabilities,
    CameraDescriptor,
    CameraEvent,
    CameraFeature,
    CameraFocusInfo,
    CameraInfo,
    CameraSetting,
    CameraStatus,
    CameraTemperatureStatus,
    CapabilityEvidence,
    DiscoveryAttempt,
    ExposureState,
    FileNamingField,
    FileNamingState,
    FocusResult,
    HeldAutofocusState,
    IntegerRange,
    LensStatus,
    LiveViewCapabilities,
    LiveViewMagnificationResult,
    LiveViewStartRequest,
    MediaItem,
    StorageStatus,
    camera_profile,
)
from .recording import observation as recording_observation
from .recording import outcome as recording_outcome
from .recording import require_operation
from .rtp import (
    RtpAudioChunk,
    RtpError,
    RtpLiveViewSession,
    RtpSessionFactory,
    create_udp_rtp_session,
    parse_sdp,
    pyav_decoder_available,
    resolve_local_ipv4,
)
from .shooting_settings import exact_setting, observation, require_requested_value, responded, valid_key, valid_string

ENGINE_NAME = "ccapi"
_POLL_DOWNLOAD_READS = sys.platform == "win32"
ENGINE_VERSION = "CCAPI HTTP"
MAX_JSON_BYTES = 2 * 1024 * 1024
MAX_ERROR_BYTES = 2_000
MAX_LIVE_VIEW_SCAN_BYTES = 16 * 1024 * 1024
MAX_LIVE_VIEW_FRAME_BYTES = 12 * 1024 * 1024
MAX_MULTIPART_BOUNDARY_CHARS = 200
MAX_MULTIPART_LINE_BYTES = 8 * 1024
MAX_MULTIPART_HEADER_BYTES = 16 * 1024
MAX_MULTIPART_HEADER_COUNT = 32
MAX_RTP_SESSION_DESCRIPTION_BYTES = 64 * 1024
RTP_AUDIO_FEATURE = "LIVE_VIEW_RTP_AUDIO"
MAX_MEDIA_THUMBNAIL_BYTES = 8 * 1024 * 1024
MAX_MEDIA_PREVIEW_BYTES = 32 * 1024 * 1024
MAX_MEDIA_INVENTORY_ITEMS = 1000
MAX_MEDIA_INVENTORY_REQUESTS = 512
MAX_MEDIA_INVENTORY_CONTAINERS = 512
MAX_MEDIA_INVENTORY_SECONDS = 30.0
MEDIA_INVENTORY_READ_TIMEOUT = 2.0
MAX_MEDIA_INVENTORY_PATH_CHARS = 2048
MAX_MEDIA_LIST_REQUESTS = 10_000
MAX_MEDIA_LIST_CONTAINERS = 4_096
MULTIPART_START_RETRY_DELAYS = (0.1, 0.2, 0.4, 0.8)
JPEG_FRAME_BUSY_RETRY_DELAYS = (0.05, 0.1)
MAX_CAPABILITY_EVIDENCE_ITEMS = 256
MAX_CAPABILITY_EVIDENCE_ITEM_CHARS = 512
MAX_DISCOVERY_TRACE_ATTEMPTS = 16
MAX_DISCOVERY_TRACE_KEYS = 32
MAX_DISCOVERY_TRACE_KEY_CHARS = 64
MAX_DEVICE_STATUS_TEXT_CHARS = 512
MAX_EVENT_BYTES = 256 * 1024
MAX_EVENT_KEYS = 64
MAX_EVENT_KEY_CHARS = 128
TRANSFER_CHUNK_BYTES = 64 * 1024
HALF_PRESS_SECONDS = 0.35
MAX_HELD_AUTOFOCUS_SECONDS = 30.0
HTTP_METHODS = ("GET", "PUT", "POST", "DELETE")
COMMAND_METHODS = {"PUT", "POST"}
PRIMARY_SETTING_KEYS = {"iso", "shutter", "aperture", "whitebalance"}
IMAGE_QUALITY_SETTING_KEY = "stillimagequality"
IMAGE_QUALITY_FIELDS = ("raw", "jpeg", "heif")
WB_SHIFT_SETTING_KEY = "wbshift"
WB_SHIFT_FIELDS = ("ba", "mg")
ZOOM_SETTING_KEY = "zoom"
ZOOM_PATH_SUFFIX = "/shooting/control/zoom"
LIVE_VIEW_MAGNIFICATION_PATH_SUFFIX = "/shooting/settings/lvzoom"
MOVIE_MODE_SETTING_KEY = "moviemode"
MOVIE_MODE_PATH_SUFFIX = "/shooting/control/moviemode"
MOVIE_MODE_VALUES = ("off", "on")
STILL_CARD_SELECTION_SETTING_KEY = "cardselectionstillimage"
MOVIE_CARD_SELECTION_SETTING_KEY = "cardselectionmovie"
CARD_SELECTION_VALUES = ("none", "card1", "card2")
CARD_SELECTION_ENDPOINTS = {
    STILL_CARD_SELECTION_SETTING_KEY: "/functions/cardselection/stillimage",
    MOVIE_CARD_SELECTION_SETTING_KEY: "/functions/cardselection/movie",
}
BEEP_SETTING_KEY = "beep"
DISPLAY_OFF_SETTING_KEY = "displayoff"
AUTO_POWER_OFF_SETTING_KEY = "autopoweroff"
AUTO_POWER_OFF_IMMEDIATELY = "immediately"
AUTO_POWER_OFF_SETTING_VALUES = frozenset({"30", "60", "120", "180", "300", "600", "disable"})
DEVICE_FUNCTION_SETTING_ENDPOINTS = {
    BEEP_SETTING_KEY: (
        "/functions/beep",
        frozenset({"enable", "disable", "disabletouch"}),
    ),
    DISPLAY_OFF_SETTING_KEY: (
        "/functions/displayoff",
        frozenset({"10", "20", "30", "60", "120", "180"}),
    ),
    AUTO_POWER_OFF_SETTING_KEY: (
        "/functions/autopoweroff",
        AUTO_POWER_OFF_SETTING_VALUES | {AUTO_POWER_OFF_IMMEDIATELY},
    ),
}
SOUND_RECORDING_LEVEL_SETTING_KEY = "soundrecordinglevel"
SOUND_RECORDING_LEVEL_INTMIC_SETTING_KEY = "soundrecordinglevelintmic"
SOUND_RECORDING_LEVEL_EXTMIC_SETTING_KEY = "soundrecordinglevelextmic"
SOUND_RECORDING_LEVEL_ACC_SETTING_KEY = "soundrecordinglevelacc"
SOUND_RECORDING_LEVEL_ENDPOINTS = {
    SOUND_RECORDING_LEVEL_SETTING_KEY: "/shooting/settings/soundrecording/level",
    SOUND_RECORDING_LEVEL_INTMIC_SETTING_KEY: "/shooting/settings/soundrecording/level/intmic",
    SOUND_RECORDING_LEVEL_EXTMIC_SETTING_KEY: "/shooting/settings/soundrecording/level/extmic",
    SOUND_RECORDING_LEVEL_ACC_SETTING_KEY: "/shooting/settings/soundrecording/level/acc",
}
SOUND_RECORDING_LEVEL_SETTING_KEYS = SOUND_RECORDING_LEVEL_ENDPOINTS.keys()
SOUND_RECORDING_SETTING_KEY = "soundrecording"
SOUND_RECORDING_MODE_INTMIC_SETTING_KEY = "soundrecordingmodeintmic"
SOUND_RECORDING_MODE_EXTMIC_SETTING_KEY = "soundrecordingmodeextmic"
SOUND_RECORDING_MODE_ACC_SETTING_KEY = "soundrecordingmodeacc"
WIND_FILTER_SETTING_KEY = "windfilter"
WIND_FILTER_INTMIC_SETTING_KEY = "windfilterintmic"
WIND_FILTER_EXTMIC_SETTING_KEY = "windfilterextmic"
WIND_FILTER_ACC_SETTING_KEY = "windfilteracc"
ATTENUATOR_SETTING_KEY = "attenuator"
ATTENUATOR_INTMIC_SETTING_KEY = "attenuatorintmic"
ATTENUATOR_EXTMIC_SETTING_KEY = "attenuatorextmic"
ATTENUATOR_ACC_SETTING_KEY = "attenuatoracc"
SOUND_RECORDING_ENDPOINTS = {
    SOUND_RECORDING_SETTING_KEY: (
        "/shooting/settings/soundrecording",
        frozenset({"auto", "manual", "enable", "disable"}),
    ),
    SOUND_RECORDING_MODE_INTMIC_SETTING_KEY: (
        "/shooting/settings/soundrecording/mode/intmic",
        frozenset({"auto", "manual", "disable"}),
    ),
    SOUND_RECORDING_MODE_EXTMIC_SETTING_KEY: (
        "/shooting/settings/soundrecording/mode/extmic",
        frozenset({"auto", "manual", "disable"}),
    ),
    SOUND_RECORDING_MODE_ACC_SETTING_KEY: (
        "/shooting/settings/soundrecording/mode/acc",
        frozenset({"auto", "manual", "disable"}),
    ),
    WIND_FILTER_SETTING_KEY: (
        "/shooting/settings/soundrecording/windfilter",
        frozenset({"auto", "enable", "disable"}),
    ),
    WIND_FILTER_INTMIC_SETTING_KEY: (
        "/shooting/settings/soundrecording/windfilter/intmic",
        frozenset({"auto", "enable", "disable"}),
    ),
    WIND_FILTER_EXTMIC_SETTING_KEY: (
        "/shooting/settings/soundrecording/windfilter/extmic",
        frozenset({"auto", "enable", "disable"}),
    ),
    WIND_FILTER_ACC_SETTING_KEY: (
        "/shooting/settings/soundrecording/windfilter/acc",
        frozenset({"auto", "enable", "disable"}),
    ),
    ATTENUATOR_SETTING_KEY: (
        "/shooting/settings/soundrecording/attenuator",
        frozenset({"enable", "disable", "auto", "manual"}),
    ),
    ATTENUATOR_INTMIC_SETTING_KEY: (
        "/shooting/settings/soundrecording/attenuator/intmic",
        frozenset({"enable", "disable", "auto", "manual"}),
    ),
    ATTENUATOR_EXTMIC_SETTING_KEY: (
        "/shooting/settings/soundrecording/attenuator/extmic",
        frozenset({"enable", "disable", "auto", "manual"}),
    ),
    ATTENUATOR_ACC_SETTING_KEY: (
        "/shooting/settings/soundrecording/attenuator/acc",
        frozenset({"enable", "disable", "auto", "manual"}),
    ),
}
MAX_STRUCTURED_SETTING_OPTIONS = 256
MAX_FOCUS_BRACKETING_OPTIONS = 1024
FOCUS_BRACKETING_SETTING_KEY = "focusbracketing"
FOCUS_BRACKETING_NUMBER_SETTING_KEY = "focusbracketingnumberofshots"
FOCUS_BRACKETING_INCREMENT_SETTING_KEY = "focusbracketingfocusincrement"
FOCUS_BRACKETING_SMOOTHING_SETTING_KEY = "focusbracketingexposuresmoothing"
FOCUS_BRACKETING_STRING_ENDPOINTS = {
    FOCUS_BRACKETING_SETTING_KEY: (
        "/shooting/settings/focusbracketing",
        frozenset({"enable", "disable"}),
    ),
    FOCUS_BRACKETING_SMOOTHING_SETTING_KEY: (
        "/shooting/settings/focusbracketing/exposuresmoothing",
        frozenset({"enable", "disable"}),
    ),
}
FOCUS_BRACKETING_INTEGER_ENDPOINTS = {
    FOCUS_BRACKETING_NUMBER_SETTING_KEY: "/shooting/settings/focusbracketing/numberofshots",
    FOCUS_BRACKETING_INCREMENT_SETTING_KEY: "/shooting/settings/focusbracketing/focusincrement",
}
FOCUS_BRACKETING_SETTING_KEYS = FOCUS_BRACKETING_STRING_ENDPOINTS.keys() | FOCUS_BRACKETING_INTEGER_ENDPOINTS.keys()
MAX_STRING_SETTING_OPTIONS = 256
MAX_STRING_SETTING_VALUE_LENGTH = 128
MOVIE_QUALITY_SETTING_KEY = "moviequality"
HIGH_FRAME_RATE_SETTING_KEY = "highframerate"
MOVIE_CROPPING_SETTING_KEY = "moviecropping"
MOVIE_FORMAT_SETTING_KEY = "movieformat"
MOVIE_SETTING_ENDPOINTS: dict[str, tuple[str, frozenset[str] | None]] = {
    MOVIE_QUALITY_SETTING_KEY: ("/shooting/settings/moviequality", None),
    HIGH_FRAME_RATE_SETTING_KEY: (
        "/shooting/settings/highframerate",
        frozenset({"enable", "disable"}),
    ),
    MOVIE_CROPPING_SETTING_KEY: (
        "/shooting/settings/moviecropping",
        frozenset({"enable", "disable"}),
    ),
    MOVIE_FORMAT_SETTING_KEY: (
        "/shooting/settings/movieformat",
        None,
    ),
}
MOVIE_SETTING_KEYS = MOVIE_SETTING_ENDPOINTS.keys()
DIRECTORY_SELECTION_SETTING_KEY = "directoryselection"
DIRECTORY_SELECTION_PATH_SUFFIX = "/functions/directory/directoryselection"
DIRECTORY_CREATE_PATH_SUFFIX = "/functions/directory/createdirectory"
DIRECTORY_CREATE_NAME_PATTERN = re.compile(r"^(?:[A-Z0-9_]{5})?$")
DIRECTORY_CREATED_NAME_PATTERN = re.compile(r"^[A-Z0-9_]{5}$")
DIRECTORY_SELECTION_PATTERN = re.compile(r"^[0-9]{3}[A-Z0-9_]{5}$")
STILL_FILENAME_MODES = frozenset({"preset_code", "usersetting1", "usersetting2"})
FILE_NAMING_ENDPOINTS = {
    FileNamingField.STILL_FILENAME_MODE: ("/functions/filename/stills/filename", "value"),
    FileNamingField.STILL_USER_SETTING_1: ("/functions/filename/stills/usersetting1", "usersetting1"),
    FileNamingField.STILL_USER_SETTING_2: ("/functions/filename/stills/usersetting2", "usersetting2"),
    FileNamingField.MOVIE_INDEX: ("/functions/filename/movies/index", "index"),
    FileNamingField.MOVIE_REEL_NUMBER: ("/functions/filename/movies/reelnum", "value"),
    FileNamingField.MOVIE_CLIP_NUMBER: ("/functions/filename/movies/clipnum", "value"),
    FileNamingField.MOVIE_USER_DEFINED: ("/functions/filename/movies/userdefined", "userdefined"),
}
FILE_NAMING_TEXT_PATTERNS = {
    FileNamingField.STILL_USER_SETTING_1: re.compile(r"^[A-Z0-9][A-Z0-9_]{3}$"),
    FileNamingField.STILL_USER_SETTING_2: re.compile(r"^[A-Z0-9][A-Z0-9_]{2}$"),
    FileNamingField.MOVIE_INDEX: re.compile(r"^[A-Z0-9][A-Z0-9_]$"),
    FileNamingField.MOVIE_USER_DEFINED: re.compile(r"^[A-Z0-9]{5}$"),
}
CCAPI_NO_API_LIST_VALUE = "No list of APIs"
CCAPI_DEVELOPER_API_PATH = "/ccapi/ver100/topurlfordev"
SETTING_ALIASES = {
    "iso": "iso",
    "tv": "shutter",
    "shutter": "shutter",
    "shutterspeed": "shutter",
    "av": "aperture",
    "aperture": "aperture",
    "wb": "whitebalance",
    "whitebalance": "whitebalance",
    "white_balance": "whitebalance",
}
SETTING_LABELS = {
    "iso": "ISO",
    STILL_CARD_SELECTION_SETTING_KEY: "Still-image card",
    MOVIE_CARD_SELECTION_SETTING_KEY: "Movie card",
    BEEP_SETTING_KEY: "Beep",
    DISPLAY_OFF_SETTING_KEY: "Auto display off",
    AUTO_POWER_OFF_SETTING_KEY: "Auto power off",
    SOUND_RECORDING_LEVEL_SETTING_KEY: "Sound recording level",
    SOUND_RECORDING_LEVEL_INTMIC_SETTING_KEY: "Internal microphone level",
    SOUND_RECORDING_LEVEL_EXTMIC_SETTING_KEY: "External microphone level",
    SOUND_RECORDING_LEVEL_ACC_SETTING_KEY: "Accessory microphone level",
    SOUND_RECORDING_SETTING_KEY: "Sound recording",
    SOUND_RECORDING_MODE_INTMIC_SETTING_KEY: "Internal microphone mode",
    SOUND_RECORDING_MODE_EXTMIC_SETTING_KEY: "External microphone mode",
    SOUND_RECORDING_MODE_ACC_SETTING_KEY: "Accessory microphone mode",
    WIND_FILTER_SETTING_KEY: "Wind filter",
    WIND_FILTER_INTMIC_SETTING_KEY: "Internal microphone wind filter",
    WIND_FILTER_EXTMIC_SETTING_KEY: "External microphone wind filter",
    WIND_FILTER_ACC_SETTING_KEY: "Accessory microphone wind filter",
    ATTENUATOR_SETTING_KEY: "Attenuator",
    ATTENUATOR_INTMIC_SETTING_KEY: "Internal microphone attenuator",
    ATTENUATOR_EXTMIC_SETTING_KEY: "External microphone attenuator",
    ATTENUATOR_ACC_SETTING_KEY: "Accessory microphone attenuator",
    FOCUS_BRACKETING_SETTING_KEY: "Focus bracketing",
    FOCUS_BRACKETING_NUMBER_SETTING_KEY: "Focus bracketing shots",
    FOCUS_BRACKETING_INCREMENT_SETTING_KEY: "Focus increment",
    FOCUS_BRACKETING_SMOOTHING_SETTING_KEY: "Exposure smoothing",
    MOVIE_QUALITY_SETTING_KEY: "Movie quality",
    HIGH_FRAME_RATE_SETTING_KEY: "High frame rate",
    MOVIE_CROPPING_SETTING_KEY: "Movie cropping",
    MOVIE_FORMAT_SETTING_KEY: "Movie recording format",
    DIRECTORY_SELECTION_SETTING_KEY: "Capture directory",
    "shutter": "Tv",
    "aperture": "Av",
    "whitebalance": "WB",
    "afmethod": "AF method",
    "afoperation": "AF operation",
    "drivemode": "Drive mode",
    "meteringmode": "Metering",
    "picturestyle": "Picture style",
    "moviemode": "Movie mode",
    "shootingmode": "Shooting mode",
    "stillimagequality": "Image quality",
    "stillimagequality.raw": "RAW quality",
    "stillimagequality.jpeg": "JPEG quality",
    "stillimagequality.heif": "HEIF quality",
    "wbshift.ba": "WB shift B/A",
    "wbshift.mg": "WB shift M/G",
    "moviequality": "Movie quality",
    "colortemperature": "Color temperature",
    "exposurecompensation": "Exposure compensation",
    "alomode": "Auto Lighting Optimizer",
    "ae": "AE mode",
    "zoom": "Zoom",
}
_DEFAULT_RTP_FACTORY = object()


def _host_daylight_saving_at(requested: datetime) -> bool:
    # astimezone() carries a fixed offset, whose dst() is normally None.
    # Query host DST for this exact instant, including transition boundaries.
    return time.localtime(requested.timestamp()).tm_isdst > 0


@dataclass(frozen=True)
class CcapiOperation:
    method: str
    path: str


@dataclass(frozen=True)
class DirectoryOperations:
    read: CcapiOperation
    write: CcapiOperation
    create: CcapiOperation


@dataclass(frozen=True)
class FileNamingOperations:
    values: Mapping[FileNamingField, tuple[CcapiOperation, CcapiOperation]]


@dataclass(frozen=True)
class CcapiResponse:
    status: int
    headers: Mapping[str, str]
    body: bytes


@dataclass(frozen=True)
class CcapiLiveViewGeometry:
    position_x: int
    position_y: int
    position_width: int
    position_height: int

    def camera_position(self, normalized_x: float, normalized_y: float) -> tuple[int, int]:
        x = self.position_x + int(normalized_x * self.position_width)
        y = self.position_y + int(normalized_y * self.position_height)
        return (
            min(max(x, self.position_x), self.position_x + self.position_width - 1),
            min(max(y, self.position_y), self.position_y + self.position_height - 1),
        )


@dataclass
class CcapiStreamResponse:
    status: int
    headers: Mapping[str, str]
    body: BinaryIO

    def close(self) -> None:
        self.body.close()


@dataclass(frozen=True)
class CcapiMultipartOperations:
    start_live_view: CcapiOperation
    stop_live_view: CcapiOperation
    open_stream: CcapiOperation
    close_stream: CcapiOperation
    stop_payload: Mapping[str, object] | None = None


@dataclass(frozen=True)
class CcapiJpegOperations:
    start_live_view: CcapiOperation
    stop_live_view: CcapiOperation
    frame_paths: tuple[str, ...]
    stop_payload: Mapping[str, object] | None = None


@dataclass(frozen=True)
class _CcapiLiveViewStop:
    source: str
    operation: CcapiOperation
    payload: tuple[tuple[str, object], ...] | None
    close_stream: CcapiOperation | None = None


class _CcapiLiveViewSizeUnsupported(BridgeError):
    def __init__(self, path: str) -> None:
        super().__init__(
            "LIVE_VIEW_SIZE_UNSUPPORTED",
            f"Canon rejected the requested Live View size at {path}: Mode not supported.",
            status_code=502,
            feature=CameraFeature.LIVE_VIEW.value,
            engine=ENGINE_NAME,
        )


def parse_multipart_boundary(content_type: str | None) -> str:
    parts = [part.strip() for part in (content_type or "").split(";")]
    if not parts or parts[0].casefold() != "multipart/x-mixed-replace":
        raise _multipart_error(
            f"Canon multipart Live View returned {content_type or 'no Content-Type'}; "
            "expected multipart/x-mixed-replace."
        )
    raw_boundary = next(
        (
            part.split("=", 1)[1].strip()
            for part in parts[1:]
            if "=" in part and part.split("=", 1)[0].strip().casefold() == "boundary"
        ),
        "",
    )
    if len(raw_boundary) >= 2 and raw_boundary.startswith('"') and raw_boundary.endswith('"'):
        raw_boundary = raw_boundary[1:-1]
    boundary = raw_boundary.removeprefix("--")
    if (
        not boundary
        or len(boundary) > MAX_MULTIPART_BOUNDARY_CHARS
        or any(ord(character) not in range(33, 127) or character == '"' for character in boundary)
    ):
        raise _multipart_error("Canon multipart Live View returned a missing or invalid ASCII boundary.")
    return boundary


class CcapiMultipartReader:
    def __init__(self, body: BinaryIO, boundary: str) -> None:
        self._body = body
        self._delimiter = f"--{boundary}"
        self._closing_delimiter = f"--{boundary}--"

    def next_frame(self) -> bytes | None:
        if not self._seek_boundary():
            return None
        headers: dict[str, str] = {}
        header_bytes = 0
        while True:
            line = self._read_line()
            if line is None:
                raise _multipart_error("Canon multipart Live View ended while reading part headers.")
            if not line:
                break
            header_bytes += len(line)
            if header_bytes > MAX_MULTIPART_HEADER_BYTES or len(headers) >= MAX_MULTIPART_HEADER_COUNT:
                raise _multipart_error("Canon multipart Live View part headers exceeded the safety limit.")
            if ":" not in line:
                raise _multipart_error("Canon multipart Live View returned a malformed part header.")
            name, value = line.split(":", 1)
            name = name.strip().casefold()
            if not name or name in headers:
                raise _multipart_error("Canon multipart Live View returned a duplicate or empty part header.")
            headers[name] = value.strip()
        if headers.get("content-type", "").split(";", 1)[0].strip().casefold() != "image/jpeg":
            raise _multipart_error("Canon multipart Live View part is not image/jpeg.")
        length_text = headers.get("content-length", "")
        if not length_text.isascii() or not length_text.isdigit():
            raise _multipart_error("Canon multipart Live View returned an invalid Content-Length.")
        length = int(length_text)
        if not 1 <= length <= MAX_LIVE_VIEW_FRAME_BYTES:
            raise _multipart_error(
                f"Canon multipart Live View frame length {length} is outside the safety limit."
            )
        frame = bytearray()
        while len(frame) < length:
            chunk = self._body.read(length - len(frame))
            if not chunk:
                raise _multipart_error("Canon multipart Live View ended before the JPEG frame was complete.")
            frame.extend(chunk)
        value = bytes(frame)
        if len(value) < 4 or not value.startswith(b"\xff\xd8") or not value.endswith(b"\xff\xd9"):
            raise _multipart_error("Canon multipart Live View part did not contain a complete JPEG frame.")
        return value

    def _seek_boundary(self) -> bool:
        scanned = 0
        while True:
            line = self._read_line()
            if line is None:
                raise _multipart_error("Canon multipart Live View ended before the next boundary.")
            scanned += len(line)
            if scanned > MAX_MULTIPART_HEADER_BYTES:
                raise _multipart_error("Canon multipart Live View preamble exceeded the safety limit.")
            if line == self._delimiter:
                return True
            if line == self._closing_delimiter:
                return False

    def _read_line(self) -> str | None:
        value = self._body.readline(MAX_MULTIPART_LINE_BYTES + 2)
        if not value:
            return None
        if len(value) > MAX_MULTIPART_LINE_BYTES + 1 or not value.endswith(b"\n"):
            raise _multipart_error("Canon multipart Live View line exceeded the safety limit or was incomplete.")
        return value[:-1].removesuffix(b"\r").decode("latin-1")


class CcapiMultipartSession:
    def __init__(self, response: CcapiStreamResponse, boundary: str) -> None:
        self._response = response
        self._boundary = boundary
        self._condition = threading.Condition()
        self._latest_frame: bytes | None = None
        self._produced_generation = 0
        self._consumed_generation = 0
        self._frame_epoch = 0
        self._terminal_error: Exception | None = None
        self._closed = False
        self._worker = threading.Thread(target=self._drain, name="ccapi-multipart-live-view", daemon=True)
        self._worker.start()

    def discard_pending_frames(self) -> None:
        with self._condition:
            self._frame_epoch += 1
            self._consumed_generation = self._produced_generation
            self._latest_frame = None
            self._condition.notify_all()

    def next_frame(self, timeout: float = 15.0) -> bytes:
        deadline = time.monotonic() + timeout
        with self._condition:
            while (
                not self._closed
                and self._produced_generation <= self._consumed_generation
                and self._terminal_error is None
            ):
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    raise _multipart_error("Timed out waiting for the next Canon multipart Live View frame.")
                self._condition.wait(remaining)
            self._check_usable_locked()
            if self._produced_generation > self._consumed_generation:
                assert self._latest_frame is not None
                self._consumed_generation = self._produced_generation
                return self._latest_frame
            if self._terminal_error is not None:
                if isinstance(self._terminal_error, BridgeError):
                    raise self._terminal_error
                raise _multipart_error(f"Canon multipart Live View stream failed: {self._terminal_error}")
            raise _multipart_error("Canon multipart Live View stream is closed.")

    def wait_until_ready(self, timeout: float = 15.0) -> bytes:
        deadline = time.monotonic() + max(timeout, 0.0)
        with self._condition:
            while (
                not self._closed
                and self._latest_frame is None
                and self._terminal_error is None
            ):
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    raise _multipart_error("Timed out waiting for the first Canon multipart Live View frame.")
                self._condition.wait(remaining)
            self._check_usable_locked()
            if self._latest_frame is not None:
                return self._latest_frame
            if self._terminal_error is not None:
                if isinstance(self._terminal_error, BridgeError):
                    raise self._terminal_error
                raise _multipart_error(f"Canon multipart Live View stream failed: {self._terminal_error}")
            raise _multipart_error("Canon multipart Live View stream closed before its first frame.")

    def check_usable(self) -> None:
        with self._condition:
            self._check_usable_locked()

    def _check_usable_locked(self) -> None:
        if self._closed:
            raise _multipart_error("Canon multipart Live View stream is closed.")
        if self._terminal_error is not None:
            if isinstance(self._terminal_error, BridgeError):
                raise self._terminal_error
            raise _multipart_error(f"Canon multipart Live View stream failed: {self._terminal_error}")

    def close(self) -> None:
        with self._condition:
            if self._closed:
                return
            self._closed = True
            self._condition.notify_all()
        with suppress(Exception):
            self._response.close()

    def _drain(self) -> None:
        try:
            reader = CcapiMultipartReader(self._response.body, self._boundary)
            while True:
                with self._condition:
                    if self._closed:
                        return
                    epoch = self._frame_epoch
                try:
                    frame = reader.next_frame()
                except Exception:
                    with self._condition:
                        if self._closed:
                            return
                        if epoch != self._frame_epoch:
                            continue
                    raise
                with self._condition:
                    if self._closed:
                        return
                    if epoch != self._frame_epoch:
                        continue
                    if frame is None:
                        raise _multipart_error("Canon multipart Live View stream ended unexpectedly.")
                    self._latest_frame = frame
                    self._produced_generation += 1
                    self._condition.notify_all()
        except Exception as error:
            with self._condition:
                if not self._closed:
                    self._terminal_error = error
                self._condition.notify_all()
        finally:
            with suppress(Exception):
                self._response.close()


def _multipart_error(message: str) -> BridgeError:
    return BridgeError(
        "INVALID_LIVE_VIEW_MULTIPART",
        message,
        status_code=502,
        feature=CameraFeature.LIVE_VIEW_MULTIPART.value,
        engine=ENGINE_NAME,
    )


class CcapiTransport(Protocol):
    def request(
        self,
        method: str,
        url: str,
        *,
        body: bytes | None = None,
        headers: Mapping[str, str] | None = None,
        timeout: float = 15.0,
        max_bytes: int = MAX_JSON_BYTES,
        strict_control: bool = False,
    ) -> CcapiResponse: ...

    def open_stream(
        self,
        method: str,
        url: str,
        *,
        headers: Mapping[str, str] | None = None,
        timeout: float = 60.0,
        follow_redirects: bool = True,
        strict_control: bool = False,
    ) -> CcapiStreamResponse: ...

    def close(self) -> None: ...


class _NoCcapiRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


class _CancellableSocketReader(RawIOBase):
    """Read one Windows download socket without waiting a full idle timeout to cancel."""

    def __init__(self, sock: socket.socket, lease: BinaryIO, cancellation: MediaCancellation) -> None:
        self._socket = sock
        self._lease = lease
        self._cancellation = cancellation
        self._timeout = sock.gettimeout()

    def readable(self) -> bool:
        return True

    def readinto(self, buffer) -> int:
        if not len(buffer):
            return 0
        deadline = None if self._timeout is None else time.monotonic() + self._timeout
        while True:
            self._cancellation.check()
            interval = 0.1 if deadline is None else min(0.1, deadline - time.monotonic())
            if interval <= 0:
                raise TimeoutError("timed out")
            if self._socket.gettimeout() != interval:
                self._socket.settimeout(interval)
            try:
                return self._socket.recv_into(buffer)
            except TimeoutError as error:
                if error.errno is not None:
                    raise
                # Retry the raw receive, never a timed-out buffered makefile or the HTTP GET.
                continue

    def close(self) -> None:
        try:
            self._lease.close()
        finally:
            super().close()


class _CcapiDownloadAbort:
    """Own sockets for one request, including its redirects, never the session.

    On Windows shutdown alone may not wake a pending recv. Only the download
    worker reads or closes the HTTPResponse and its buffer.
    """

    def __init__(self, cancellation: MediaCancellation) -> None:
        self.cancellation = cancellation
        self._lock = threading.Lock()
        self._sockets: list[socket.socket] = []
        self._cancelled = False
        cancellation.register(self.abort)

    def watch(self, connection_socket: socket.socket) -> None:
        with self._lock:
            # Redirect handlers close earlier response bodies before opening the
            # next hop. Retire those sockets rather than retaining stale owners.
            self._sockets = [active for active in self._sockets if active.fileno() >= 0]
            self._sockets.append(connection_socket)
            cancelled = self._cancelled
        if cancelled:
            self._shutdown(connection_socket)
        self.cancellation.check()

    @staticmethod
    def _shutdown(connection_socket: socket.socket) -> None:
        with suppress(OSError):
            connection_socket.shutdown(socket.SHUT_RDWR)

    def abort(self) -> None:
        with self._lock:
            self._cancelled = True
            sockets = tuple(self._sockets)
        for connection_socket in sockets:
            self._shutdown(connection_socket)

    def release(self) -> None:
        self.cancellation.unregister(self.abort)
        with self._lock:
            self._sockets.clear()

    def handlers(self) -> tuple[HTTPHandler, HTTPSHandler]:
        owner = self

        class DownloadResponse(HTTPResponse):
            def __init__(self, sock, *args, **kwargs):
                super().__init__(sock, *args, **kwargs)
                # Keep urllib's socket-file reference alive after it closes the connection.
                self.fp = BufferedReader(_CancellableSocketReader(sock, self.fp, owner.cancellation))

        def connected(connection: HTTPConnection) -> None:
            assert connection.sock is not None
            owner.watch(connection.sock)
            if _POLL_DOWNLOAD_READS:
                # CONNECT responses and the TLS handshake keep their original socket timeout.
                connection.response_class = DownloadResponse

        class DownloadHTTPConnection(HTTPConnection):
            def connect(self) -> None:
                super().connect()
                connected(self)

        class DownloadHTTPSConnection(HTTPSConnection):
            def connect(self) -> None:
                super().connect()
                connected(self)

        class DownloadHTTPHandler(HTTPHandler):
            def http_open(self, req):
                return self.do_open(DownloadHTTPConnection, req)

        class DownloadHTTPSHandler(HTTPSHandler):
            def https_open(self, req):
                return self.do_open(DownloadHTTPSConnection, req, context=self._context)

        return DownloadHTTPHandler(), DownloadHTTPSHandler()


class _CcapiDownloadBody:
    def __init__(self, body: BinaryIO, owner: _CcapiDownloadAbort) -> None:
        self._body = body
        self._owner = owner

    def __getattr__(self, name):
        return getattr(self._body, name)

    def read(self, size: int = -1) -> bytes:
        self._owner.cancellation.check()
        try:
            chunk = self._body.read(size)
        except Exception:
            self._owner.cancellation.check()
            raise
        self._owner.cancellation.check()
        return chunk

    def close(self) -> None:
        try:
            self._body.close()
        finally:
            self._owner.release()


# Existing physical control operations only. This does not opt them into strict
# configuration framing or change their legacy redirect policy.
_CONTROL_BODY_ROUTES = (
    ("POST", "/shooting/control/shutterbutton"),
    ("PUT", "/shooting/control/shutterbutton/manual"),
    ("POST", "/shooting/control/shutterbutton/manual"),
    ("POST", "/shooting/control/af"),
    ("POST", "/shooting/liveview"),
    ("DELETE", "/shooting/liveview"),
    ("POST", "/shooting/liveview/rtp"),
    ("DELETE", "/shooting/liveview/multipart"),
)

# These finite status reads can hold the same provider lock as a saved Stop.
# Bound their bodies without opting them into control ACK or strict framing
# rules. This is not a whole-status/Stop deadline or a streaming-media budget.
_STATUS_BODY_PATHS = (
    "/devicestatus/batterylist",
    "/devicestatus/battery",
    "/devicestatus/storage",
    "/devicestatus/currentstorage",
    "/contents",
    "/shooting/information/recordable",
    "/devicestatus/lens",
    "/devicestatus/temperature",
    # Advertised optional settings also run inside status()'s provider lock.
    "/functions/cardselection/stillimage",
    "/functions/cardselection/movie",
    "/functions/beep",
    "/functions/displayoff",
)

# These one-shot focus commands share complete-ACK checks and the cooperative
# body budget. Their legacy redirects, success forms and no-retry policy remain.
_FOCUS_CONTROL_ACK_ROUTES = (
    ("POST", "/shooting/control/drivefocus"),
    ("PUT", "/shooting/liveview/afframeposition"),
    ("POST", "/shooting/liveview/clickwb"),
)

# Compatibility REC receipts only; modern recording outcomes and transport
# body/deadline/redirect policy retain their independent contracts.
_LEGACY_RECORDING_ACK_ROUTES = (
    ("POST", "/shooting/control/recbutton"),
    ("PUT", "/shooting/control/recbutton"),
)


def _read_ccapi_body_with_deadline(body: BinaryIO, limit: int, deadline: float) -> bytes:
    # Cooperative budget between single buffered reads. DNS, open, headers and
    # any one blocking read cannot be forcibly cancelled here. Late bytes are
    # rejected before publishing success; callers still join the same producer.
    chunks = []
    total = 0
    reader = getattr(body, "read1", body.read)
    while total < limit:
        if time.monotonic() >= deadline:
            raise TimeoutError("CCAPI response body deadline elapsed")
        chunk = reader(min(4096, limit - total))
        if time.monotonic() >= deadline:
            raise TimeoutError("CCAPI response body deadline elapsed")
        if not chunk:
            break
        chunks.append(chunk)
        total += len(chunk)
    return b"".join(chunks)


class UrllibCcapiTransport:
    def __init__(self, username: str = "", password: str = "") -> None:
        self._authorization: str | None = None
        if username:
            credential = base64.b64encode(f"{username}:{password}".encode()).decode()
            self._authorization = f"Basic {credential}"

    def request(
        self,
        method: str,
        url: str,
        *,
        body: bytes | None = None,
        headers: Mapping[str, str] | None = None,
        timeout: float = 15.0,
        max_bytes: int = MAX_JSON_BYTES,
        strict_control: bool = False,
    ) -> CcapiResponse:
        resource_path = urlsplit(url).path
        configuration_resource = strict_control or (
            resource_path.endswith((DIRECTORY_CREATE_PATH_SUFFIX, DIRECTORY_SELECTION_PATH_SUFFIX,
                                    ZOOM_PATH_SUFFIX, MOVIE_MODE_PATH_SUFFIX, "/functions/datetime",
                                    "/functions/sensorcleaning", "/functions/autopoweroff", "/deviceinformation"))
            or "/shooting/settings" in resource_path
            or any(resource_path.endswith(suffix) for suffix, _ in FILE_NAMING_ENDPOINTS.values())
        )
        control_resource = any(
            method == control_method and resource_path.endswith(suffix)
            for control_method, suffix in _CONTROL_BODY_ROUTES + _FOCUS_CONTROL_ACK_ROUTES
        )
        status_resource = method == "GET" and resource_path.endswith(_STATUS_BODY_PATHS)
        deadline = time.monotonic() + timeout if configuration_resource or control_resource or status_resource else None
        response = self._open(
            method, url, body=body, headers=headers, timeout=timeout,
            follow_redirects=method != "DELETE" and not configuration_resource, strict_control=strict_control,
        )
        try:
            if method != "DELETE" and not 200 <= response.status < 300:
                # The received status already proves rejection. An optional
                # diagnostic body must not turn that evidence into an unknown
                # command result when it is oversized, truncated, or unreadable.
                payload = b""
                if not configuration_resource:
                    with suppress(OSError, HTTPException):
                        limit = min(max_bytes, MAX_ERROR_BYTES)
                        payload = (response.body.read(limit) if deadline is None else
                                   _read_ccapi_body_with_deadline(response.body, limit, deadline))
                return CcapiResponse(response.status, response.headers, payload)
            try:
                if deadline is None:
                    payload = response.body.read(max_bytes + 1)
                else:
                    payload = _read_ccapi_body_with_deadline(response.body, max_bytes + 1, deadline)
            except (OSError, HTTPException) as error:
                raise BridgeError(
                    "CCAPI_UNREACHABLE",
                    "The camera CCAPI response was interrupted; command completion is unknown.",
                    status_code=502,
                    engine=ENGINE_NAME,
                ) from error
            if len(payload) > max_bytes:
                raise BridgeError(
                    "CCAPI_RESPONSE_TOO_LARGE",
                    f"The camera response exceeded the {max_bytes}-byte safety limit.",
                    status_code=502,
                    engine=ENGINE_NAME,
                )
            declared_length = response.headers.get("content-length", "")
            if declared_length.isdigit() and len(payload) < int(declared_length):
                raise BridgeError(
                    "CCAPI_UNREACHABLE",
                    "The camera CCAPI response was truncated; command completion is unknown.",
                    status_code=502,
                    engine=ENGINE_NAME,
                )
            return CcapiResponse(response.status, response.headers, payload)
        finally:
            response.close()

    def open_stream(
        self,
        method: str,
        url: str,
        *,
        headers: Mapping[str, str] | None = None,
        timeout: float = 60.0,
        follow_redirects: bool = True,
        strict_control: bool = False,
    ) -> CcapiStreamResponse:
        return self._open(method, url, headers=headers, timeout=timeout, follow_redirects=follow_redirects,
                          strict_control=strict_control)

    def open_cancellable_stream(
        self,
        method: str,
        url: str,
        *,
        cancellation: MediaCancellation,
        headers: Mapping[str, str] | None = None,
        timeout: float = 60.0,
        follow_redirects: bool = True,
    ) -> CcapiStreamResponse:
        cancellation.check()
        owner = _CcapiDownloadAbort(cancellation)
        response = None
        try:
            response = self._open(method, url, headers=headers, timeout=timeout,
                                  follow_redirects=follow_redirects, download_abort=owner)
            cancellation.check()
            return CcapiStreamResponse(response.status, response.headers, _CcapiDownloadBody(response.body, owner))
        except Exception:
            if response is not None:
                response.close()
            owner.release()
            cancellation.check()
            raise

    def close(self) -> None:
        self._authorization = None

    def _open(
        self,
        method: str,
        url: str,
        *,
        body: bytes | None = None,
        headers: Mapping[str, str] | None = None,
        timeout: float,
        follow_redirects: bool = True,
        strict_control: bool = False,
        download_abort: _CcapiDownloadAbort | None = None,
    ) -> CcapiStreamResponse:
        request_headers = {
            "Accept": "application/json,*/*",
            "Cache-Control": "no-cache",
            "User-Agent": "Open-EOS-Control-Bridge/0.1",
            **(headers or {}),
        }
        if self._authorization:
            request_headers["Authorization"] = self._authorization
        if body is not None:
            request_headers.setdefault("Content-Type", "application/json; charset=utf-8")
        request = Request(url, data=body, headers=request_headers, method=method)
        try:
            if download_abort is not None:
                handlers = list(download_abort.handlers())
                if not follow_redirects:
                    handlers.append(_NoCcapiRedirect())
                response = build_opener(*handlers).open(request, timeout=timeout)
            elif follow_redirects:
                response = urlopen(request, timeout=timeout)  # noqa: S310 - user-selected camera origin is intentional.
            else:
                response = build_opener(_NoCcapiRedirect()).open(request, timeout=timeout)
        except HTTPError as error:
            response = error
        except (OSError, HTTPException, URLError) as error:
            raise BridgeError(
                "CCAPI_UNREACHABLE",
                f"Could not reach the camera CCAPI endpoint: {_network_error_detail(error)}",
                status_code=502,
                engine=ENGINE_NAME,
            ) from error
        resource_path = urlsplit(url).path
        strict_setting = strict_control or ("/shooting/settings" in resource_path
                          or resource_path.endswith((ZOOM_PATH_SUFFIX, MOVIE_MODE_PATH_SUFFIX,
                                                     "/functions/datetime", "/functions/sensorcleaning",
                                                     "/functions/autopoweroff", "/deviceinformation")))
        if strict_setting and 200 <= int(response.status) < 300:
            get_all = getattr(response.headers, "get_all", None)
            ambiguous = callable(get_all) and any(
                len(get_all(name, [])) > 1 for name in
                ("Content-Length", "Transfer-Encoding", "Content-Range", "Content-Encoding")
            )
            transfer = response.headers.get("Transfer-Encoding")
            encoding = response.headers.get("Content-Encoding")
            if ambiguous or transfer not in {None, "chunked"} or encoding not in {None, "identity"}:
                response.close()
                raise BridgeError("INVALID_CCAPI_RESPONSE", "Ambiguous setting HTTP framing.",
                                  status_code=502, engine=ENGINE_NAME)
        response_headers = {key.casefold(): value for key, value in response.headers.items()}
        return CcapiStreamResponse(int(response.status), response_headers, response)


class _CcapiHTTPError(BridgeError):
    def __init__(self, method: str, path: str, response: CcapiResponse) -> None:
        preview = response.body.decode("utf-8", errors="replace").strip()[:MAX_ERROR_BYTES]
        suffix = f" Body: {preview}" if preview else ""
        super().__init__(
            "CCAPI_HTTP_ERROR",
            f"Camera request {method} {path} returned HTTP {response.status}.{suffix}",
            status_code=502,
            engine=ENGINE_NAME,
        )
        self.camera_status = response.status
        self.camera_message: str | None = None
        try:
            value = json.loads(response.body)
        except (json.JSONDecodeError, UnicodeDecodeError):
            value = None
        if isinstance(value, dict) and isinstance(value.get("message"), str):
            self.camera_message = value["message"].strip()


def _connection_failure_reason(error: BridgeError) -> ConnectionFailureReason:
    # The upstream HTTP status is retained separately from the legacy Bridge 502.
    # Neither the camera body nor a diagnostic message can grant auth/TLS evidence.
    if isinstance(error, _CcapiHTTPError):
        if error.camera_status in {401, 403}:
            return ConnectionFailureReason.AUTHENTICATION_REJECTED
        if error.camera_status == 404:
            return ConnectionFailureReason.ENDPOINT_NOT_FOUND
        return ConnectionFailureReason.HTTP_ERROR
    cause: BaseException | None = error
    for _ in range(16):
        if isinstance(cause, ssl.SSLError):
            return ConnectionFailureReason.TLS_ERROR
        if isinstance(cause, socket.gaierror):
            return ConnectionFailureReason.HOST_NOT_FOUND
        if isinstance(cause, TimeoutError):
            return ConnectionFailureReason.TIMEOUT
        if isinstance(cause, URLError):
            # URLError may carry plain diagnostic text, which is not evidence.
            cause = cause.reason if isinstance(cause.reason, BaseException) else cause.__cause__
            continue
        if isinstance(cause, (OSError, HTTPException)):
            return ConnectionFailureReason.UNREACHABLE
        if cause is None:
            break
        cause = cause.__cause__
    return ConnectionFailureReason.DISCOVERY_FAILED


class CcapiEngine:
    name = ENGINE_NAME

    def __init__(
        self,
        transport_factory: Callable[[str, str], CcapiTransport] | None = None,
        *,
        sleeper: Callable[[float], None] = time.sleep,
        rtp_session_factory: RtpSessionFactory | None | object = _DEFAULT_RTP_FACTORY,
        route_resolver: Callable[[str], str | None] = resolve_local_ipv4,
    ) -> None:
        self._transport_factory = transport_factory or UrllibCcapiTransport
        self._sleeper = sleeper
        if rtp_session_factory is _DEFAULT_RTP_FACTORY:
            self._rtp_session_factory = create_udp_rtp_session if pyav_decoder_available() else None
        else:
            self._rtp_session_factory = rtp_session_factory
        self._route_resolver = route_resolver

    def health(self) -> tuple[bool, str | None, str | None]:
        rtp = "PyAV RTP decoder ready." if self._rtp_session_factory else "PyAV RTP decoder unavailable."
        return True, ENGINE_VERSION, f"Enter a camera CCAPI URL to use the network engine. {rtp}"

    def open_connection(self, base_url: str, username: str = "", password: str = "") -> CcapiSession:
        normalized = normalize_base_url(base_url)
        transport = self._transport_factory(username, password)
        session = CcapiSession(
            normalized,
            transport,
            sleeper=self._sleeper,
            rtp_session_factory=self._rtp_session_factory,
            rtp_destination_address=self._route_resolver(normalized),
        )
        try:
            session.initialize()
            info = session.info()
            session.camera = CameraDescriptor(
                id=_camera_id(normalized),
                model=info.model,
                port=normalized,
                engine=self.name,
            )
            return session
        except Exception:
            session.close()
            raise


class CcapiSession:
    engine_name = ENGINE_NAME

    def __init__(
        self,
        base_url: str,
        transport: CcapiTransport,
        *,
        sleeper: Callable[[float], None] = time.sleep,
        rtp_session_factory: RtpSessionFactory | None = None,
        rtp_destination_address: str | None = None,
    ) -> None:
        self.base_url = base_url
        self.transport = transport
        self.camera = CameraDescriptor(
            id=_camera_id(base_url),
            model="Canon Camera",
            port=base_url,
            engine=self.engine_name,
        )
        self._sleep = sleeper
        self._rtp_session_factory = rtp_session_factory
        self._rtp_destination_address = rtp_destination_address
        self._lock = threading.RLock()
        self._event_lock = threading.Lock()
        self._closed = False
        self._initialized = False
        self._api_prefixes = ["/ccapi/ver100"]
        self._preferred_prefix = "/ccapi/ver100"
        self._operations: set[CcapiOperation] = set()
        self._observed: set[CameraFeature] = {CameraFeature.DESKTOP_BRIDGE}
        self._discovery_trace: list[DiscoveryAttempt] = []
        self._discovery_trace_truncated = False
        self._cached_info: CameraInfo | None = None
        self._settings_cache: dict[str, object] | None = None
        self._file_naming_cache: FileNamingState | None = None
        self._setting_paths: dict[str, str] = {}
        self._camera_sleep_path: str | None = None
        self._discovery_source = "unknown"
        self._recording: bool | None = None
        self._recording_stop_operation: CcapiOperation | None = None
        self._recording_last_stop_operation: CcapiOperation | None = None
        self._bulb_exposure_active: bool | None = False
        self._bulb_release_operation: CcapiOperation | None = None
        self._bulb_start_confirmed = False
        self._short_control_release: tuple[CcapiOperation, dict[str, object], CameraFeature] | None = None
        self._held_autofocus_owner: str | None = None
        self._held_autofocus_active: bool | None = False
        self._held_autofocus_timer: threading.Timer | None = None
        self._completed_autofocus_owners: deque[str] = deque(maxlen=64)
        self._shutter_release_unconfirmed = False
        self._temperature_status: CameraTemperatureStatus | None = None
        self._live_view_active = False
        self._pending_live_view_stop: _CcapiLiveViewStop | None = None
        self._live_view_stop_unconfirmed = False
        self._active_live_view_source: str | None = None
        self._rtp_session: RtpLiveViewSession | None = None
        self._multipart_session: CcapiMultipartSession | None = None
        self._active_multipart_operations: CcapiMultipartOperations | None = None
        self._active_jpeg_operations: CcapiJpegOperations | None = None
        self._live_view_size_control = True
        self._maintenance_control_active = False
        self._maintenance_stop_owned = False
        self._maintenance_restore_request: LiveViewStartRequest | None = None
        self._maintenance_restore_owner: str | None = None
        self._maintenance_restore_dispatch: str | None = None
        self._rejected_live_view_sizes: set[str] = set()
        self._active_live_view_size: str | None = None
        self._live_view_magnification: tuple[int, list[int]] | None = None
        self._requested_fps = 1
        self._frame_key = 0
        self._latest_live_view_geometry: CcapiLiveViewGeometry | None = None
        self._media_cache: dict[str, MediaItem] = {}
        self._media_descending_order_supported: bool | None = None
        self._last_error: str | None = None

    def initialize(self) -> None:
        with self._lock:
            self._require_open()
            if self._initialized:
                return
            self._discovery_trace.clear()
            self._discovery_trace_truncated = False
            failures: list[str] = []
            reasons: set[ConnectionFailureReason] = set()
            for path in ("/ccapi", "/ccapi/"):
                try:
                    try:
                        value = self._request_json("GET", path)
                    except BridgeError as error:
                        self._record_discovery_failure(f"GET {path}", error)
                        raise
                    if not isinstance(value, dict):
                        self._record_discovery_attempt(
                            DiscoveryAttempt(endpoint=f"GET {path}", outcome="INVALID_RESPONSE")
                        )
                        raise BridgeError(
                            "INVALID_CCAPI_RESPONSE",
                            f"Camera discovery {path} did not return a JSON object.",
                            status_code=502,
                            engine=self.engine_name,
                        )
                    if value.get("value") != CCAPI_NO_API_LIST_VALUE:
                        self._parse_discovery(value, source=f"GET {path}")
                        self._record_discovery_response(
                            endpoint=f"GET {path}",
                            outcome="OPERATIONS" if self._operations else "ZERO_OPERATIONS",
                            response=value,
                        )
                        if self._operations:
                            self._initialized = True
                            return
                    else:
                        self._record_discovery_response(
                            endpoint=f"GET {path}", outcome="NO_API_LIST", response=value
                        )

                    reasons.add(ConnectionFailureReason.DISCOVERY_FAILED)
                    developer_endpoint = f"GET {CCAPI_DEVELOPER_API_PATH}"
                    try:
                        value = self._request_json("GET", CCAPI_DEVELOPER_API_PATH)
                    except BridgeError as error:
                        self._record_discovery_failure(developer_endpoint, error)
                        raise
                    if not isinstance(value, dict):
                        self._record_discovery_attempt(
                            DiscoveryAttempt(endpoint=developer_endpoint, outcome="INVALID_RESPONSE")
                        )
                        raise BridgeError(
                            "INVALID_CCAPI_RESPONSE",
                            f"Camera developer API {CCAPI_DEVELOPER_API_PATH} did not return a JSON object.",
                            status_code=502,
                            engine=self.engine_name,
                        )
                    self._parse_discovery(
                        value,
                        source=f"GET {CCAPI_DEVELOPER_API_PATH} (Canon developer API fallback)",
                    )
                    self._record_discovery_response(
                        endpoint=developer_endpoint,
                        outcome="OPERATIONS" if self._operations else "ZERO_OPERATIONS",
                        response=value,
                    )
                    if not self._operations:
                        raise BridgeError(
                            "INVALID_CCAPI_RESPONSE",
                            f"Camera developer API {CCAPI_DEVELOPER_API_PATH} did not advertise any valid operations.",
                            status_code=502,
                            engine=self.engine_name,
                        )
                    self._initialized = True
                    return
                except BridgeError as error:
                    failures.append(f"GET {path}: {error.message}")
                    reasons.add(_connection_failure_reason(error))

            for prefix in ("/ccapi/ver110", "/ccapi/ver100"):
                path = f"{prefix}/deviceinformation"
                try:
                    try:
                        value = self._request_json("GET", path)
                    except BridgeError as error:
                        self._record_discovery_failure(f"GET {path}", error)
                        raise
                    if not isinstance(value, dict):
                        self._record_discovery_attempt(
                            DiscoveryAttempt(endpoint=f"GET {path}", outcome="INVALID_RESPONSE")
                        )
                        raise BridgeError(
                            "INVALID_CCAPI_RESPONSE",
                            f"Camera identity {path} did not return a JSON object.",
                            status_code=502,
                            engine=self.engine_name,
                        )
                    self._api_prefixes = [prefix]
                    self._preferred_prefix = prefix
                    self._discovery_source = f"GET {path} (identity fallback)"
                    self._record_discovery_response(
                        endpoint=f"GET {path}",
                        outcome="IDENTITY",
                        response=value,
                        operation_count=0,
                    )
                    self._cached_info = self._camera_info(value)
                    self._observed.add(CameraFeature.CAMERA_IDENTITY)
                    self._initialized = True
                    return
                except BridgeError as error:
                    failures.append(f"GET {path}: {error.message}")
                    reasons.add(_connection_failure_reason(error))

            detail = "\n".join(f"- {failure}" for failure in failures[-6:])
            raise BridgeError(
                "CCAPI_DISCOVERY_FAILED",
                f"Failed to discover a Canon CCAPI camera at {self.base_url}.\n{detail}",
                status_code=502,
                engine=self.engine_name,
                # Enum declaration order is the bounded recovery priority. A fallback
                # 404 must not hide earlier auth, TLS, or transport evidence.
                connection_reason=next(reason for reason in ConnectionFailureReason if reason in reasons),
            )

    def close(self) -> None:
        with self._lock:
            if self._closed:
                return
            try:
                self.stop_event_polling()
            except BridgeError as error:
                self._last_error = error.message
            release_error = None
            if self._short_control_release is not None:
                try:
                    self._release_short_control_locked()
                except BridgeError:
                    release_error = self._shutter_release_error(disconnected=True)
                    self._last_error = release_error.message
            if self._bulb_release_operation is not None:
                try:
                    self._release_bulb_locked()
                except BridgeError:
                    release_error = self._shutter_release_error(disconnected=True)
                    self._last_error = release_error.message
            if self._pending_live_view_stop is not None:
                try:
                    self._stop_live_view_locked()
                except BaseException as error:
                    if isinstance(error, BridgeError):
                        error = self._live_view_stop_error(disconnected=True)
                        self._last_error = error.message
                    if release_error is None:
                        release_error = error
            self._live_view_active = False
            self._active_live_view_source = None
            self._close_live_view_receivers()
            self._settings_cache = None
            self._file_naming_cache = None
            self._media_cache.clear()
            try:
                self.transport.close()
            finally:
                self._closed = True
            if release_error is not None:
                raise release_error

    def info(self) -> CameraInfo:
        with self._lock:
            self._ensure_initialized()
            if self._cached_info is not None:
                return self._cached_info
            value = self._first_json(self._versioned_paths("/deviceinformation"), required=True)
            if not isinstance(value, dict):
                raise BridgeError(
                    "INVALID_CCAPI_RESPONSE",
                    "Camera identity did not return a JSON object.",
                    status_code=502,
                    engine=self.engine_name,
                )
            self._cached_info = self._camera_info(value)
            self._observed.add(CameraFeature.CAMERA_IDENTITY)
            return self._cached_info

    def status(self) -> CameraStatus:
        with self._lock:
            self._ensure_initialized()
            battery = self._first_json(
                self._versioned_paths("/devicestatus/batterylist") + self._versioned_paths("/devicestatus/battery")
            )
            storage = self._first_json(
                self._versioned_paths("/devicestatus/storage")
                + self._versioned_paths("/devicestatus/currentstorage")
                + [self._api_path("GET", "/contents")]
            )
            recordable_operation = self._operation("GET", "/shooting/information/recordable")
            recordable_value = (
                self._first_json([recordable_operation.path]) if recordable_operation is not None else None
            )
            recordable_status = _recordable_status(recordable_value)
            if recordable_status is None:
                self._observed.discard(CameraFeature.RECORDABLE_STATUS)
            else:
                self._observed.add(CameraFeature.RECORDABLE_STATUS)
            lens_operation = self._operation("GET", "/devicestatus/lens")
            lens_value = self._first_json([lens_operation.path]) if lens_operation is not None else None
            lens_status = _lens_status(lens_value)
            if lens_status is None:
                self._observed.discard(CameraFeature.LENS_STATUS)
            else:
                self._observed.add(CameraFeature.LENS_STATUS)
            temperature_operation = self._operation("GET", "/devicestatus/temperature")
            temperature_value = (
                self._first_json([temperature_operation.path]) if temperature_operation is not None else None
            )
            refreshed_temperature = _temperature_status(temperature_value)
            if refreshed_temperature is not None:
                self._temperature_status = refreshed_temperature
                self._observed.add(CameraFeature.TEMPERATURE_STATUS)
            settings = self._load_settings(force=True)
            battery_status = _battery_status(battery)
            storage_status = _storage_status(storage)
            if battery is not None:
                self._observed.add(CameraFeature.BATTERY_STATUS)
            if storage is not None:
                self._observed.add(CameraFeature.STORAGE_STATUS)
            rtp_audio = getattr(self._rtp_session, "audio_status", None) if self._rtp_session else None
            return CameraStatus(
                battery=battery_status,
                recording=self._recording,
                bulb_exposure_active=self._bulb_exposure_active,
                shutter_release_unconfirmed=self._shutter_release_unconfirmed,
                held_autofocus_active=(
                    self._held_autofocus_active
                    if self.held_autofocus_supported or self._held_autofocus_owner is not None else None
                ),
                live_view_stop_unconfirmed=self._live_view_stop_unconfirmed,
                mode=_setting_value(settings, "shootingmode") or "unknown",
                media=storage_status,
                exposure=ExposureState(
                    iso=_setting_value(settings, "iso") or "-",
                    shutter=_first_setting_value(settings, "tv", "shutterspeed", "shutter") or "-",
                    aperture=_first_setting_value(settings, "av", "aperture") or "-",
                    white_balance=_first_setting_value(settings, "wb", "whitebalance", "white_balance") or "-",
                ),
                recordable_shots=recordable_status[0] if recordable_status is not None else None,
                remaining_recording_seconds=recordable_status[1] if recordable_status is not None else None,
                lens=lens_status,
                temperature=self._temperature_status,
                raw={
                    "engine": self.engine_name,
                    "baseUrl": self.base_url,
                    "apiVersions": self._api_prefixes,
                    "battery": battery,
                    "storage": storage,
                    "recordable": recordable_value,
                    "lens": lens_value,
                    "temperature": temperature_value,
                    "liveViewSource": self._active_live_view_source,
                    "rtpSource": self._rtp_session.source_url if self._rtp_session else None,
                    "rtpAudio": rtp_audio,
                    "lastError": self._last_error,
                },
            )

    def capabilities(self) -> CameraCapabilities:
        with self._lock:
            self._ensure_initialized()
            settings = self._load_settings(force=False)
            file_naming = self._load_file_naming(force=False)
            controls = self._camera_settings(settings)
            supported = {CameraFeature.DESKTOP_BRIDGE, CameraFeature.CAMERA_IDENTITY, *self._observed}
            control_keys = {control.key for control in controls}
            if control_keys & {"iso", "shutter", "aperture"}:
                supported.add(CameraFeature.EXPOSURE_CONTROL)
            if "whitebalance" in control_keys:
                supported.add(CameraFeature.WHITE_BALANCE_CONTROL)
            if ZOOM_SETTING_KEY in control_keys:
                supported.add(CameraFeature.ZOOM_CONTROL)
            if MOVIE_MODE_SETTING_KEY in control_keys:
                supported.add(CameraFeature.MOVIE_MODE_CONTROL)
            if control_keys & CARD_SELECTION_ENDPOINTS.keys():
                supported.add(CameraFeature.CARD_SELECTION_CONTROL)
            if control_keys & SOUND_RECORDING_LEVEL_SETTING_KEYS:
                supported.add(CameraFeature.SOUND_RECORDING_LEVEL_CONTROL)
            if control_keys & SOUND_RECORDING_ENDPOINTS.keys():
                supported.add(CameraFeature.SOUND_RECORDING_CONTROL)
            if FOCUS_BRACKETING_SETTING_KEY in control_keys:
                supported.add(CameraFeature.FOCUS_BRACKETING_CONTROL)
            if control_keys & MOVIE_SETTING_KEYS:
                supported.add(CameraFeature.MOVIE_SETTINGS_CONTROL)
            if DIRECTORY_SELECTION_SETTING_KEY in control_keys and self._directory_operations() is not None:
                supported.add(CameraFeature.DIRECTORY_CONTROL)
            if file_naming is not None:
                supported.add(CameraFeature.FILE_NAMING_CONTROL)
            if control_keys - PRIMARY_SETTING_KEYS:
                supported.add(CameraFeature.ADVANCED_SETTINGS)
            jpeg_live_view_supported = self._supports_jpeg_live_view()
            multipart_live_view_supported = self._supports_multipart_live_view()
            rtp_live_view_supported = self._supports_rtp_live_view()
            live_view_magnification = self._load_live_view_magnification()
            if jpeg_live_view_supported or multipart_live_view_supported or rtp_live_view_supported:
                supported.add(CameraFeature.LIVE_VIEW)
            if jpeg_live_view_supported:
                supported.add(CameraFeature.LIVE_VIEW_JPEG_POLLING)
            if rtp_live_view_supported:
                supported.add(CameraFeature.LIVE_VIEW_RTP)
            if multipart_live_view_supported:
                supported.add(CameraFeature.LIVE_VIEW_MULTIPART)
            if live_view_magnification is not None:
                supported.add(CameraFeature.LIVE_VIEW_MAGNIFICATION)
            if self._operation("POST", "/shooting/control/recbutton") or self._operation(
                "PUT", "/shooting/control/recbutton"
            ):
                supported.add(CameraFeature.VIDEO_RECORDING)
            if (
                self._operation("POST", "/shooting/control/shutterbutton")
                or self._operation("PUT", "/shooting/control/shutterbutton/manual")
                or self._operation("POST", "/shooting/control/shutterbutton/manual")
            ):
                supported.add(CameraFeature.STILL_CAPTURE)
            if self._operation("PUT", "/shooting/control/shutterbutton/manual") or self._operation(
                "POST", "/shooting/control/shutterbutton/manual"
            ):
                supported.add(CameraFeature.SHUTTER_HALF_PRESS)
                supported.add(CameraFeature.BULB_EXPOSURE)
            if (
                self._operation("POST", "/shooting/control/af")
                or self._operation("PUT", "/shooting/control/shutterbutton/manual")
                or self._operation("POST", "/shooting/control/shutterbutton/manual")
            ):
                supported.add(CameraFeature.AUTOFOCUS)
            if self._supports_coordinate_tap_focus():
                supported.add(CameraFeature.TAP_FOCUS)
            if self._supports_coordinate_click_white_balance():
                supported.add(CameraFeature.CLICK_WHITE_BALANCE)
            if self._operation("POST", "/shooting/control/drivefocus"):
                supported.add(CameraFeature.FOCUS_DRIVE)
            if self._supports("GET", "/contents"):
                supported.update(
                    {
                        CameraFeature.MEDIA_BROWSER,
                        CameraFeature.MEDIA_THUMBNAIL,
                        CameraFeature.MEDIA_PREVIEW,
                        CameraFeature.MEDIA_DOWNLOAD,
                    }
                )
            if self._supports_media_delete():
                supported.add(CameraFeature.MEDIA_DELETE)
            if self._supports_media_modify():
                supported.update(
                    {
                        CameraFeature.MEDIA_PROTECT,
                        CameraFeature.MEDIA_RATING,
                        CameraFeature.MEDIA_ROTATE,
                        CameraFeature.MEDIA_ARCHIVE,
                    }
                )
            if self._event_polling_operations() is not None:
                supported.add(CameraFeature.EVENT_POLLING)
            if self._camera_clock_operations() is not None:
                supported.add(CameraFeature.CAMERA_CLOCK_SYNC)
            if self._operation("POST", "/functions/sensorcleaning") is not None:
                supported.add(CameraFeature.SENSOR_CLEANING)
            if self._camera_sleep_path is not None:
                supported.add(CameraFeature.CAMERA_SLEEP)

            candidates = set(CameraFeature) - {CameraFeature.USB_DIAGNOSTICS}
            live_sizes = (
                [
                    size
                    for size in ("SMALL", "MEDIUM", "LARGE")
                    if size not in self._rejected_live_view_sizes
                ]
                if jpeg_live_view_supported and self._live_view_size_control
                else ([self._active_live_view_size] if jpeg_live_view_supported and self._active_live_view_size else [])
            )
            live_sources = []
            if rtp_live_view_supported:
                live_sources.append("CCAPI_RTP")
            if multipart_live_view_supported:
                live_sources.append("CCAPI_MULTIPART")
            if jpeg_live_view_supported:
                live_sources.append("CCAPI_JPEG_POLLING")
            model = self.info().model
            live_view_available = CameraFeature.LIVE_VIEW in supported or live_view_magnification is not None
            return CameraCapabilities(
                shutter_autofocus_supported=self.shutter_autofocus_supported,
                held_autofocus_supported=self.held_autofocus_supported,
                focus_info_supported=(
                    self._operation("GET", "/shooting/liveview/flipdetail") is not None
                    and CameraFeature.LIVE_VIEW in supported
                ),
                profile=camera_profile(model),
                supported=sorted(supported, key=str),
                planned=sorted(candidates - supported, key=str),
                reasons={
                    CameraFeature.RECORDABLE_STATUS.value: (
                        "The camera must advertise GET shooting/information/recordable and return Canon's "
                        "documented nullable integer payload."
                    ),
                    CameraFeature.LENS_STATUS.value: (
                        "The camera must advertise GET devicestatus/lens and return Canon's documented "
                        "mount/name payload."
                    ),
                    CameraFeature.TEMPERATURE_STATUS.value: (
                        "The camera must advertise GET devicestatus/temperature and return a documented "
                        "Canon status value."
                    ),
                    CameraFeature.EVENT_POLLING.value: (
                        "The camera must advertise both GET and DELETE for the Canon event polling endpoint."
                    ),
                    CameraFeature.MEDIA_PROTECT.value: (
                        "The camera must advertise PUT for Canon contents before file protection can be changed."
                    ),
                    CameraFeature.MEDIA_RATING.value: (
                        "The camera must advertise PUT for Canon contents before file ratings can be changed."
                    ),
                    CameraFeature.MEDIA_ROTATE.value: (
                        "The camera must advertise PUT for Canon contents before display rotation can be changed."
                    ),
                    CameraFeature.MEDIA_ARCHIVE.value: (
                        "The camera must advertise PUT for Canon contents before media archive state can be changed."
                    ),
                    CameraFeature.MEDIA_PREVIEW.value: (
                        "Canon kind=display requires an advertised GET contents operation and is eligible only "
                        "for JPEG or CR3 items; the camera can still reject an individual file."
                    ),
                    CameraFeature.MEDIA_UPLOAD.value: (
                        "Direct CCAPI upload remains unavailable because no verified Canon upload operation "
                        "is advertised or implemented."
                    ),
                    CameraFeature.CAMERA_CLOCK_SYNC.value: (
                        "The camera must advertise both GET and PUT for the Canon date-time endpoint "
                        "in the same API version."
                    ),
                    CameraFeature.SENSOR_CLEANING.value: (
                        "The camera must advertise the Canon POST sensor-cleaning endpoint."
                    ),
                    CameraFeature.CAMERA_SLEEP.value: (
                        "The camera must advertise matching GET and PUT Auto Power Off endpoints and "
                        "include immediately in its current ability."
                    ),
                    CameraFeature.DIRECTORY_CONTROL.value: (
                        "The camera must advertise directory creation plus matching readable and writable "
                        "directory selection in the same CCAPI version, and return a valid ability list."
                    ),
                    CameraFeature.FILE_NAMING_CONTROL.value: (
                        "The camera must advertise the complete same-version Canon still and movie "
                        "file-naming endpoint group and return valid values and ranges."
                    ),
                    CameraFeature.LIVE_VIEW_RTP.value: (self._rtp_capability_reason()),
                    CameraFeature.LIVE_VIEW_MULTIPART.value: (
                        "The camera must advertise matching GET and DELETE Canon multipart Live View "
                        "endpoints together with the regular Live View lifecycle in one API version."
                    ),
                    CameraFeature.LIVE_VIEW_MAGNIFICATION.value: (
                        "The camera must advertise matching GET and PUT Canon /shooting/settings/lvzoom "
                        "endpoints in one API version and return a strict string value/ability payload."
                    ),
                    CameraFeature.FOCUS_DRIVE.value: (
                        "The camera did not advertise the verified CCAPI POST drivefocus operation."
                    ),
                    CameraFeature.ZOOM_CONTROL.value: (
                        "The camera must advertise readable and writable Canon zoom control in the same API version."
                    ),
                    CameraFeature.CARD_SELECTION_CONTROL.value: (
                        "The camera must advertise matching GET and PUT Canon card-selection endpoints "
                        "and valid card abilities."
                    ),
                    CameraFeature.SOUND_RECORDING_CONTROL.value: (
                        "The camera must advertise matching GET and PUT Canon sound-recording-setting "
                        "endpoints and valid documented abilities."
                    ),
                    CameraFeature.SOUND_RECORDING_LEVEL_CONTROL.value: (
                        "The camera must advertise matching GET and PUT Canon sound-recording-level endpoints "
                        "and a valid integer range."
                    ),
                    CameraFeature.FOCUS_BRACKETING_CONTROL.value: (
                        "The camera must advertise matching GET and PUT Canon focus-bracketing endpoints "
                        "and valid documented abilities."
                    ),
                    CameraFeature.MOVIE_SETTINGS_CONTROL.value: (
                        "The camera must advertise matching GET and PUT Canon movie-setting endpoints "
                        "and valid documented abilities."
                    ),
                    CameraFeature.MOVIE_MODE_CONTROL.value: (
                        "The camera must advertise readable and writable Canon movie mode control "
                        "in the same API version."
                    ),
                    CameraFeature.AUTOFOCUS.value: (
                        "The camera advertised neither CCAPI POST autofocus nor a verified manual half-press operation."
                    ),
                    CameraFeature.TAP_FOCUS.value: (
                        "The camera must advertise PUT afframeposition and detailed Live View metadata "
                        "for coordinate Tap AF."
                    ),
                    CameraFeature.CLICK_WHITE_BALANCE.value: (
                        "The camera must advertise POST clickwb and detailed Live View metadata for Click WB."
                    ),
                },
                live_view=(
                    LiveViewCapabilities(
                        sources=live_sources,
                        default_source=live_sources[0] if live_sources else None,
                        sizes=live_sizes if jpeg_live_view_supported else [],
                        default_size=(
                            (
                                "MEDIUM" if "MEDIUM" in live_sizes else live_sizes[0]
                            )
                            if jpeg_live_view_supported and live_sizes
                            else None
                        ),
                        magnifications=(
                            [value for value in live_view_magnification[1]]
                            if live_view_magnification is not None
                            else []
                        ),
                        current_magnification=(
                            live_view_magnification[0] if live_view_magnification is not None else None
                        ),
                        min_fps=1,
                        max_fps=30,
                    )
                    if live_view_available
                    else LiveViewCapabilities()
                ),
                settings=controls,
                file_naming=file_naming,
                evidence=self._capability_evidence(),
            )

    def poll_event(self) -> CameraEvent:
        with self._lock:
            self._ensure_initialized()
            operations = self._event_polling_operations()
        if operations is None:
            raise unsupported(CameraFeature.EVENT_POLLING.value, self.engine_name)
        poll, _ = operations
        parameter = "timeout=long" if _path_version(poll.path) >= 110 else "continue=on"
        separator = "&" if "?" in poll.path else "?"
        with self._event_lock:
            value = self._request_json(
                "GET",
                f"{poll.path}{separator}{parameter}",
                timeout=40.0,
                max_bytes=MAX_EVENT_BYTES,
            )
        if not isinstance(value, dict):
            raise BridgeError(
                "INVALID_CCAPI_EVENT",
                "Canon event polling did not return a JSON object.",
                status_code=502,
                engine=self.engine_name,
            )
        changed_keys = _safe_event_keys(value.keys())
        with self._lock:
            if not self._closed:
                self._observed.add(CameraFeature.EVENT_POLLING)
        return CameraEvent(changed_keys=changed_keys)

    def stop_event_polling(self) -> None:
        operations = self._event_polling_operations()
        if operations is None or self._closed:
            return
        _, stop = operations
        try:
            self._request_ok("DELETE", stop.path, timeout=5.0)
        except _CcapiHTTPError as error:
            if error.camera_status == 503 and error.camera_message == "Not started":
                return
            raise

    def _scoped_setting_data(
        self, key: str, *, deadline: float | None = None,
    ) -> tuple[CameraSetting, object, str, str]:
        """One fresh exact resource (or its advertised settings aggregate), no fallback."""
        self._require_open()
        if not self._initialized or not valid_key(key) or SETTING_ALIASES.get(key, key) != key:
            raise unsupported(CameraFeature.ADVANCED_SETTINGS.value, self.engine_name)
        structured = _structured_setting_parts(key)
        base = structured[0] if structured else key
        path = self._setting_paths.get(base)
        method = "POST" if key in {ZOOM_SETTING_KEY, MOVIE_MODE_SETTING_KEY} else "PUT"
        if path is None or CcapiOperation(method, path) not in self._operations:
            raise unsupported(_feature_for_setting(key).value, self.engine_name)
        read_path = path
        aggregate = False
        if CcapiOperation("GET", read_path) not in self._operations:
            read_path = path.rsplit("/", 1)[0]
            aggregate = read_path.endswith("/shooting/settings")
            if not aggregate or CcapiOperation("GET", read_path) not in self._operations:
                raise unsupported(_feature_for_setting(key).value, self.engine_name)
        deadline = min(deadline or float("inf"), time.monotonic() + 15.0)
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise BridgeError("SETTING_READBACK_TIMEOUT", "Setting readback timed out.", status_code=504)
        raw = self._request_capture_configuration_json("GET", read_path, timeout=remaining, strict_setting=True)
        if time.monotonic() >= deadline:
            raise BridgeError("SETTING_READBACK_TIMEOUT", "Setting readback timed out.", status_code=504)
        if aggregate:
            raw = raw.get(path.rsplit("/", 1)[1]) if isinstance(raw, dict) else None
        # Reuse the existing operation-specific safety validators, not cache data.
        if key == ZOOM_SETTING_KEY:
            raw = _validated_zoom_setting(raw)
        elif key == MOVIE_MODE_SETTING_KEY:
            raw = _validated_movie_mode_setting(raw)
        elif key in CARD_SELECTION_ENDPOINTS:
            raw = _validated_card_selection_setting(raw)
        elif key in DEVICE_FUNCTION_SETTING_ENDPOINTS:
            raw = _validated_string_ability_setting(raw, DEVICE_FUNCTION_SETTING_ENDPOINTS[key][1])
            if key == AUTO_POWER_OFF_SETTING_KEY and isinstance(raw, dict):
                raw["ability"] = [value for value in raw["ability"] if value != AUTO_POWER_OFF_IMMEDIATELY]
        elif key in SOUND_RECORDING_ENDPOINTS:
            raw = _validated_string_ability_setting(raw, SOUND_RECORDING_ENDPOINTS[key][1])
        elif key in SOUND_RECORDING_LEVEL_SETTING_KEYS:
            raw = _validated_integer_range_setting(raw)
        elif key in FOCUS_BRACKETING_STRING_ENDPOINTS:
            raw = _validated_string_ability_setting(raw, FOCUS_BRACKETING_STRING_ENDPOINTS[key][1])
        elif key in FOCUS_BRACKETING_INTEGER_ENDPOINTS:
            raw = _validated_integer_range_setting(raw, maximum_options=MAX_FOCUS_BRACKETING_OPTIONS)
        elif key in MOVIE_SETTING_ENDPOINTS:
            raw = _validated_string_ability_setting(raw, MOVIE_SETTING_ENDPOINTS[key][1])
        elif key == DIRECTORY_SELECTION_SETTING_KEY:
            raw = _validated_directory_selection_setting(raw)
        if not isinstance(raw, dict):
            raise BridgeError("SETTING_READBACK_INVALID", "Missing fresh setting body.", status_code=502)
        if structured and base == IMAGE_QUALITY_SETTING_KEY:
            current, abilities = raw.get("value"), raw.get("ability")
            if (not isinstance(current, dict) or not isinstance(abilities, dict) or not current
                    or set(current) != set(abilities) or not set(current) <= set(IMAGE_QUALITY_FIELDS)
                    or any(not isinstance(values, list) or not 1 <= len(values) <= 1024
                           or not all(valid_string(item) and bool(item) for item in values)
                           or len(values) != len(set(values)) or current[name] not in values
                           for name, values in abilities.items())):
                raise BridgeError("SETTING_READBACK_INVALID", "Invalid fresh image-quality siblings.", status_code=502)
        elif structured and base == WB_SHIFT_SETTING_KEY:
            current, abilities = raw.get("value"), raw.get("ability")
            if (not isinstance(current, dict) or not isinstance(abilities, dict)
                    or set(current) != set(WB_SHIFT_FIELDS) or set(abilities) != set(WB_SHIFT_FIELDS)
                    or any(type(current[name]) is not int
                           or str(current[name]) not in _bounded_integer_range_values(abilities[name])
                           for name in WB_SHIFT_FIELDS)):
                raise BridgeError("SETTING_READBACK_INVALID", "Invalid fresh white balance siblings.", status_code=502)
        elif not structured:
            values = raw.get("ability")
            if (not isinstance(raw.get("value"), str) or not isinstance(values, list)
                    or not all(isinstance(item, str) for item in values) or len(values) != len(set(values))):
                raise BridgeError("SETTING_READBACK_INVALID", "Invalid exact setting values.", status_code=502)
        control = next((item for item in self._camera_settings({base: raw}) if item.key == key), None)
        try:
            if control is None:
                raise ValueError("Missing fresh setting")
            exact_setting(control, key)
        except ValueError as error:
            raise BridgeError("SETTING_READBACK_INVALID", "Fresh setting response is incomplete or invalid.",
                              status_code=502, engine=self.engine_name) from error
        return control, raw, path, method

    def read_setting(self, key: str) -> dict[str, object]:
        deadline = time.monotonic() + 15.0
        if not self._lock.acquire(timeout=15.0):
            raise BridgeError("SETTING_READBACK_TIMEOUT", "Setting readback lock timed out.", status_code=504)
        try:
            return observation(self.engine_name, self._scoped_setting_data(key, deadline=deadline)[0])
        finally:
            self._lock.release()

    def apply_setting_outcome(self, key: str, value: str) -> dict[str, object]:
        if not self._lock.acquire(timeout=15.0):
            raise BridgeError("SETTING_WRITE_TIMEOUT", "Setting write lock timed out.", status_code=504)
        try:
            self._require_shutter_release_confirmed()
            control, raw, path, method = self._scoped_setting_data(key)
            require_requested_value(control, value)
            payload: dict[str, object] = {"value": value}
            structured = _structured_setting_parts(key)
            if key == MOVIE_MODE_SETTING_KEY:
                payload = {"action": value}
            elif (key == ZOOM_SETTING_KEY or key in SOUND_RECORDING_LEVEL_SETTING_KEYS
                  or key in FOCUS_BRACKETING_INTEGER_ENDPOINTS):
                payload = {"value": int(value)}
            elif structured:
                base, field = structured
                current = raw.get("value") if isinstance(raw, dict) else None
                fields = WB_SHIFT_FIELDS if base == WB_SHIFT_SETTING_KEY else IMAGE_QUALITY_FIELDS
                ability = raw.get("ability") if isinstance(raw, dict) else None
                if (not isinstance(current, dict) or not isinstance(ability, dict) or not current
                        or set(current) != set(ability) or not set(current) <= set(fields) or field not in current
                        or (base == WB_SHIFT_SETTING_KEY and set(current) != set(fields))):
                    raise BridgeError("INVALID_SETTING_VALUE", "Complete fresh structured siblings required.",
                                      status_code=422, engine=self.engine_name)
                updated = dict(current)
                updated[field] = int(value) if base == WB_SHIFT_SETTING_KEY else value
                if base == WB_SHIFT_SETTING_KEY and any(type(updated[item]) is not int for item in fields):
                    raise BridgeError("INVALID_SETTING_VALUE", "Invalid white balance siblings.", status_code=422)
                if (base == IMAGE_QUALITY_SETTING_KEY
                        and all(str(item).casefold() == "none" for item in updated.values())):
                    raise BridgeError("INVALID_SETTING_VALUE", "At least one still format must remain enabled.",
                                      status_code=422)
                payload = {"value": updated}
            # One frozen route. No status(), aliases, or retry after any exception.
            response = self._request(method, path, payload, max_bytes=65536)
            if (response.status not in {200, 204} or "content-range" in response.headers
                    or len(response.body) > 65536):
                raise BridgeError("INVALID_CCAPI_RESPONSE", "Incomplete setting transport response.", status_code=502)
            length = response.headers.get("content-length")
            if (length is not None and (not re.fullmatch(r"0|[1-9][0-9]*", length)
                                       or int(length) != len(response.body)
                                       or "transfer-encoding" in response.headers)):
                raise BridgeError("INVALID_CCAPI_RESPONSE", "Ambiguous setting response framing.", status_code=502)
            self._settings_cache = None
            self._observed.add(_feature_for_setting(key))
            return responded(self.engine_name, key, value, lambda: self._scoped_setting_data(key)[0])
        finally:
            self._lock.release()

    def set_setting(self, key: str, value: str) -> CameraStatus:
        with self._lock:
            self._require_shutter_release_confirmed()
            self._ensure_initialized()
            canonical = SETTING_ALIASES.get(key, key)
            settings = self._load_settings(
                canonical in CARD_SELECTION_ENDPOINTS
                or canonical in DEVICE_FUNCTION_SETTING_ENDPOINTS
                or canonical in SOUND_RECORDING_ENDPOINTS
                or canonical in SOUND_RECORDING_LEVEL_SETTING_KEYS
                or canonical == DIRECTORY_SELECTION_SETTING_KEY
                or canonical in FOCUS_BRACKETING_SETTING_KEYS
                or canonical in MOVIE_SETTING_KEYS
            )
            control = next(
                (item for item in self._camera_settings(settings) if item.key == canonical),
                None,
            )
            if control is None:
                raise unsupported(_feature_for_setting(canonical).value, self.engine_name)
            if value not in control.values:
                raise BridgeError(
                    "INVALID_SETTING_VALUE",
                    f"Value '{value}' is not advertised for {control.label}.",
                    status_code=422,
                    engine=self.engine_name,
                )
            structured = _structured_setting_parts(canonical)
            path = self._setting_paths.get(structured[0] if structured else canonical)
            if path is None:
                raise unsupported(_feature_for_setting(canonical).value, self.engine_name)
            if canonical == MOVIE_MODE_SETTING_KEY:
                self._request_ok("POST", path, {"action": value})
            elif canonical == ZOOM_SETTING_KEY:
                try:
                    zoom = int(value)
                except ValueError as error:
                    raise BridgeError(
                        "INVALID_SETTING_VALUE",
                        "Zoom value must be an integer advertised by the camera.",
                        status_code=422,
                        engine=self.engine_name,
                    ) from error
                if str(zoom) != value:
                    raise BridgeError(
                        "INVALID_SETTING_VALUE",
                        "Zoom value must be an integer advertised by the camera.",
                        status_code=422,
                        engine=self.engine_name,
                    )
                self._request_json("POST", path, {"value": zoom})
            elif canonical in SOUND_RECORDING_LEVEL_SETTING_KEYS:
                try:
                    level = int(value)
                except ValueError as error:
                    raise BridgeError(
                        "INVALID_SETTING_VALUE",
                        "Sound recording level must be an integer advertised by the camera.",
                        status_code=422,
                        engine=self.engine_name,
                    ) from error
                if str(level) != value:
                    raise BridgeError(
                        "INVALID_SETTING_VALUE",
                        "Sound recording level must be an integer advertised by the camera.",
                        status_code=422,
                        engine=self.engine_name,
                    )
                self._request_json("PUT", path, {"value": level})
            elif canonical in FOCUS_BRACKETING_INTEGER_ENDPOINTS:
                try:
                    integer = int(value)
                except ValueError as error:
                    raise BridgeError(
                        "INVALID_SETTING_VALUE",
                        f"{control.label} must be an integer advertised by the camera.",
                        status_code=422,
                        engine=self.engine_name,
                    ) from error
                if str(integer) != value:
                    raise BridgeError(
                        "INVALID_SETTING_VALUE",
                        f"{control.label} must be an integer advertised by the camera.",
                        status_code=422,
                        engine=self.engine_name,
                    )
                self._request_json("PUT", path, {"value": integer})
            elif structured:
                base_key, field = structured
                raw = settings.get(base_key)
                current = raw.get("value") if isinstance(raw, dict) else None
                if not isinstance(current, dict):
                    raise unsupported(_feature_for_setting(canonical).value, self.engine_name)
                if base_key == WB_SHIFT_SETTING_KEY and any(
                    isinstance(current.get(item), bool) or not isinstance(current.get(item), int)
                    for item in WB_SHIFT_FIELDS
                ):
                    raise unsupported(_feature_for_setting(canonical).value, self.engine_name)
                updated = dict(current)
                updated[field] = int(value) if base_key == WB_SHIFT_SETTING_KEY else value
                if base_key == IMAGE_QUALITY_SETTING_KEY:
                    active = [
                        current_value
                        for item in IMAGE_QUALITY_FIELDS
                        if (current_value := _string_value(updated.get(item)))
                    ]
                    if active and all(item.casefold() == "none" for item in active):
                        raise BridgeError(
                            "INVALID_SETTING_VALUE",
                            "At least one still image format must remain enabled.",
                            status_code=422,
                            engine=self.engine_name,
                        )
                self._request_ok("PUT", path, {"value": updated})
            else:
                self._request_ok("PUT", path, {"value": value})
            self._settings_cache = None
            self._observed.add(_feature_for_setting(canonical))
            return self.status()

    def create_directory(self, name: str) -> str:
        with self._lock:
            self._require_shutter_release_confirmed()
            self._ensure_initialized()
            if not DIRECTORY_CREATE_NAME_PATTERN.fullmatch(name):
                raise BridgeError(
                    "INVALID_DIRECTORY_NAME",
                    "Directory name must be empty or exactly five uppercase letters, numbers, or underscores.",
                    status_code=422,
                    feature=CameraFeature.DIRECTORY_CONTROL.value,
                    engine=self.engine_name,
                )
            operations = self._directory_operations()
            if operations is None:
                raise unsupported(
                    CameraFeature.DIRECTORY_CONTROL.value,
                    self.engine_name,
                    "The camera did not advertise the complete Canon directory-control endpoint group.",
                )
            response = self._request_capture_configuration_json(
                operations.create.method,
                operations.create.path,
                {"directoryname": name},
            )
            created = response.get("directoryname") if isinstance(response, dict) else None
            if not isinstance(created, str) or not DIRECTORY_CREATED_NAME_PATTERN.fullmatch(created):
                raise BridgeError(
                    "INVALID_CCAPI_RESPONSE",
                    "Canon directory creation returned an invalid directory name.",
                    status_code=502,
                    feature=CameraFeature.DIRECTORY_CONTROL.value,
                    engine=self.engine_name,
                )
            self._settings_cache = None
            try:
                self.read_capture_configuration("create-directory")
            except Exception as error:
                raise self._capture_configuration_readback_error(
                    "create-directory", name, created,
                ) from error
            self._observed.add(CameraFeature.DIRECTORY_CONTROL)
            return created

    def _capture_configuration_readback_error(
        self, operation: str, requested: str, acknowledged: str, field: FileNamingField | None = None,
    ) -> BridgeError:
        receipt: dict[str, object] = {
            "version": 1, "operation": operation, "stage": "acknowledged",
            "requestedValue": requested, "acknowledgedValue": acknowledged,
        }
        if field is not None:
            receipt["field"] = field.value
        feature = (CameraFeature.DIRECTORY_CONTROL if operation == "create-directory"
                   else CameraFeature.FILE_NAMING_CONTROL)
        return BridgeError(
            "CAPTURE_CONFIG_READBACK_FAILED",
            "Camera acknowledged the configuration write; complete readback is unavailable. Do not repeat the write.",
            status_code=502, feature=feature.value, engine=self.engine_name,
            capture_config_receipt=receipt,
        )

    def _request_capture_configuration_json(
        self, method: str, path: str, payload: dict[str, object] | None = None, *, timeout: float = 15.0,
        strict_setting: bool = False,
    ) -> object:
        response = self._request(method, path, payload, timeout=timeout, max_bytes=65536,
                                 headers={"Cache-Control": "no-cache, no-store", "Accept": "application/json"})
        if method not in {"GET", "HEAD"} and (response.status == 206
                or any(name.casefold() == "content-range" for name in response.headers)):
            raise BridgeError("INVALID_CCAPI_RESPONSE", "Partial response is not a configuration acknowledgement.",
                              status_code=502, engine=self.engine_name)
        if strict_setting and (response.status != 200 or "content-range" in response.headers
                               or len(response.body) > 65536):
            raise BridgeError("INVALID_CCAPI_RESPONSE", "Incomplete setting read response.", status_code=502)
        length = response.headers.get("content-length")
        encoding = response.headers.get("transfer-encoding")
        if (length is not None and (not re.fullmatch(r"0|[1-9][0-9]*", length)
                                   or int(length) != len(response.body) or encoding is not None)):
            raise BridgeError("INVALID_CCAPI_RESPONSE", "Ambiguous configuration response framing.",
                              status_code=502, engine=self.engine_name)

        def unique_object(pairs):
            value = {}
            for key, item in pairs:
                if key in value:
                    raise ValueError("Duplicate configuration field")
                value[key] = item
            return value

        try:
            def reject_constant(_):
                raise ValueError("Non-JSON numeric constant")

            value = json.loads(response.body, object_pairs_hook=unique_object, parse_constant=reject_constant)
            pending = [value]
            while pending:
                item = pending.pop()
                if isinstance(item, str) and re.search(r"[\ud800-\udfff]", item):
                    raise ValueError("Unpaired configuration surrogate")
                if isinstance(item, dict):
                    pending.extend(item.keys())
                    pending.extend(item.values())
                elif isinstance(item, list):
                    pending.extend(item)
            return value
        except (UnicodeDecodeError, ValueError, RecursionError) as error:
            raise BridgeError("INVALID_CCAPI_RESPONSE", "Invalid complete configuration JSON response.",
                              status_code=502, engine=self.engine_name) from error

    def read_capture_configuration(self, operation: str) -> dict[str, object]:
        """Fresh, bounded reads only; never replay an earlier configuration write."""
        deadline = time.monotonic() + 15.0
        if not self._lock.acquire(timeout=15.0):
            raise BridgeError("CAPTURE_CONFIG_READBACK_TIMEOUT", "Configuration readback lock timed out.",
                              status_code=504, engine=self.engine_name)
        try:
            self._require_open()
            if not self._initialized:
                raise BridgeError("SESSION_NOT_INITIALIZED", "Connect before reading configuration.", status_code=409)

            def read(path: str) -> object:
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    raise BridgeError("CAPTURE_CONFIG_READBACK_TIMEOUT", "Configuration readback timed out.",
                                      status_code=504, engine=self.engine_name)
                result = self._request_capture_configuration_json("GET", path, timeout=remaining)
                if time.monotonic() >= deadline:
                    raise BridgeError("CAPTURE_CONFIG_READBACK_TIMEOUT", "Configuration readback timed out.",
                                      status_code=504, engine=self.engine_name)
                return result

            if operation == "create-directory":
                operations = self._directory_operations()
                if operations is None:
                    raise unsupported(CameraFeature.DIRECTORY_CONTROL.value, self.engine_name)
                selection = _validated_directory_selection_setting(read(operations.read.path))
                if selection is None:
                    raise BridgeError("INVALID_CCAPI_RESPONSE", "Invalid fresh directory-selection state.",
                                      status_code=502, engine=self.engine_name)
                if self._settings_cache is not None:
                    self._settings_cache[DIRECTORY_SELECTION_SETTING_KEY] = selection
                self._setting_paths[DIRECTORY_SELECTION_SETTING_KEY] = operations.write.path
                self._observed.add(CameraFeature.DIRECTORY_CONTROL)
                return {"operation": operation, "directorySelection": selection}
            if operation == "set-file-naming":
                naming_operations = self._file_naming_operations()
                if naming_operations is None:
                    raise unsupported(CameraFeature.FILE_NAMING_CONTROL.value, self.engine_name)
                self._file_naming_cache = None
                responses = {field: read(operations[0].path)
                             for field, operations in naming_operations.values.items()}
                state = _validated_file_naming_state(responses)
                if state is None:
                    raise BridgeError("INVALID_CCAPI_RESPONSE", "Invalid fresh complete file-naming state.",
                                      status_code=502, engine=self.engine_name)
                self._file_naming_cache = state
                self._observed.add(CameraFeature.FILE_NAMING_CONTROL)
                return {"operation": operation, "fileNaming": state.model_dump(mode="json", by_alias=True)}
            raise BridgeError("UNSUPPORTED_CAPTURE_CONFIGURATION_READBACK", "Unknown configuration operation.",
                              status_code=409, engine=self.engine_name)
        finally:
            self._lock.release()

    def set_file_naming(self, field: FileNamingField, value: str) -> FileNamingState:
        with self._lock:
            self._require_shutter_release_confirmed()
            self._ensure_initialized()
            state = self._load_file_naming(force=False)
            operations = self._file_naming_operations()
            if state is None or operations is None:
                raise unsupported(
                    CameraFeature.FILE_NAMING_CONTROL.value,
                    self.engine_name,
                    "The camera did not advertise a valid complete Canon file-naming endpoint group.",
                )
            if not _file_naming_accepts(state, field, value):
                raise BridgeError(
                    "INVALID_FILE_NAMING_VALUE",
                    f"Value '{value}' is not valid for Canon file-naming field {field.value}.",
                    status_code=422,
                    feature=CameraFeature.FILE_NAMING_CONTROL.value,
                    engine=self.engine_name,
                )
            operation = operations.values[field][1]
            response_key = FILE_NAMING_ENDPOINTS[field][1]
            request_value: str | int = int(value) if field in {
                FileNamingField.MOVIE_REEL_NUMBER,
                FileNamingField.MOVIE_CLIP_NUMBER,
            } else value
            response = self._request_capture_configuration_json(
                operation.method, operation.path, {response_key: request_value},
            )
            if (not isinstance(response, dict) or type(response.get(response_key)) is not type(request_value)
                    or response.get(response_key) != request_value):
                raise BridgeError(
                    "INVALID_CCAPI_RESPONSE",
                    "Canon file-naming control returned an invalid update response.",
                    status_code=502,
                    feature=CameraFeature.FILE_NAMING_CONTROL.value,
                    engine=self.engine_name,
                )
            self._file_naming_cache = None
            try:
                result = self.read_capture_configuration("set-file-naming")
                updated = FileNamingState.model_validate(result["fileNaming"])
                if _file_naming_value(updated, field) != value:
                    raise self._capture_configuration_readback_error("set-file-naming", value, value, field)
            except Exception as error:
                if isinstance(error, BridgeError) and error.code == "CAPTURE_CONFIG_READBACK_FAILED":
                    raise
                raise self._capture_configuration_readback_error("set-file-naming", value, value, field) from error
            self._observed.add(CameraFeature.FILE_NAMING_CONTROL)
            return updated

    def _maintenance_clock_sample(self, path: str, deadline: float) -> dict[str, object]:
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise BridgeError("MAINTENANCE_TIMEOUT", "Maintenance read timed out.", status_code=504)
        raw = self._request_capture_configuration_json("GET", path, timeout=remaining, strict_setting=True)
        if time.monotonic() >= deadline:
            raise BridgeError("MAINTENANCE_TIMEOUT", "Maintenance read timed out.", status_code=504)
        stamp, daylight = self._validate_camera_clock_response(raw)
        offset = stamp.utcoffset().total_seconds()
        if offset % 60:
            raise BridgeError("INVALID_CCAPI_RESPONSE", "Clock offset is not a whole minute.", status_code=502)
        return {"epochSeconds": int(stamp.timestamp()), "utcOffsetMinutes": int(offset // 60),
                "daylightSaving": daylight}

    def read_maintenance(self, operation: str) -> dict[str, object]:
        require_intent(operation, False)
        deadline = time.monotonic() + 15.0
        if not self._lock.acquire(timeout=15.0):
            raise BridgeError("MAINTENANCE_TIMEOUT", "Maintenance lock timed out.", status_code=504)
        try:
            self._require_open()
            if not self._initialized:
                raise BridgeError("SESSION_NOT_INITIALIZED", "Connect before maintenance reads.", status_code=409)
            if operation == "clock-sync":
                operations = self._camera_clock_operations()
                if operations is None:
                    raise unsupported(CameraFeature.CAMERA_CLOCK_SYNC.value, self.engine_name)
                return maintenance_observation(self.engine_name, operation,
                                               self._maintenance_clock_sample(operations[0].path, deadline))
            probe = self._operation("GET", "/deviceinformation")
            if probe is None:
                raise unsupported("MAINTENANCE_READBACK", self.engine_name)
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise BridgeError("MAINTENANCE_TIMEOUT", "Maintenance read timed out.", status_code=504)
            raw = self._request_capture_configuration_json("GET", probe.path, timeout=remaining, strict_setting=True)
            if (time.monotonic() >= deadline or not isinstance(raw, dict)
                    or not isinstance(raw.get("productname"), str) or not raw["productname"].strip()):
                raise BridgeError("INVALID_CCAPI_RESPONSE", "Required camera identity read unavailable.",
                                  status_code=502)
            # Do not return identity/serial data, cached status or physical completion claims.
            return maintenance_observation(self.engine_name, operation, reachable=True)
        finally:
            self._lock.release()

    @contextmanager
    def _maintenance_controls(self) -> Iterator[None]:
        if not self._lock.acquire(timeout=15.0):
            raise BridgeError("MAINTENANCE_TIMEOUT", "Maintenance control lock timed out.", status_code=504)
        previous = self._maintenance_control_active
        try:
            self._require_open()
            if not self._initialized:
                raise BridgeError("SESSION_NOT_INITIALIZED", "Connect before maintenance.", status_code=409)
            self._maintenance_control_active = True
            yield
        finally:
            self._maintenance_control_active = previous
            self._lock.release()

    def maintenance_stop_events(self) -> None:
        with self._maintenance_controls():
            operations = self._event_polling_operations()
            if operations is None:
                raise unsupported("MAINTENANCE_CONTROLS", self.engine_name)
            self._request_ok("DELETE", operations[1].path, timeout=5.0, expected_status=204)

    def maintenance_retire(self) -> None:
        """Retire local resources only; this never acknowledges or retries camera Stop."""
        if not self._lock.acquire(timeout=15.0):
            raise BridgeError("MAINTENANCE_TIMEOUT", "Maintenance retire lock timed out.", status_code=504)
        try:
            if self._closed:
                return
            # A local-only retire must never discard a physical shutter release obligation.
            if self._short_control_release is not None or self._bulb_release_operation is not None:
                raise self._shutter_release_error(blocked=True)
            self._closed = True
            self._live_view_stop_unconfirmed |= self._pending_live_view_stop is not None
            self._live_view_active = False
            self._active_live_view_source = None
            self._maintenance_restore_request = None
            self._settings_cache = None
            self._file_naming_cache = None
            self._media_cache.clear()
            try:
                self._close_live_view_receivers()
            finally:
                self.transport.close()
        finally:
            self._lock.release()

    def _maintenance_stop_live_view(self, *, legacy_restore: bool) -> LiveViewStartRequest | None:
        with self._maintenance_controls():
            frozen = None
            if self._active_live_view_source and self._live_view_active:
                frozen = LiveViewStartRequest(fps=self._requested_fps, source=self._active_live_view_source,
                                              size=self._active_live_view_size or "MEDIUM")
            # Never leave an earlier source reusable after a second/global Stop.
            self._maintenance_restore_request = None
            self._maintenance_stop_owned = True
            self._stop_live_view_locked()
            if legacy_restore:
                self._maintenance_restore_request = frozen
            return frozen

    def maintenance_stop_live_view(self) -> LiveViewStartRequest | None:
        return self._maintenance_stop_live_view(legacy_restore=True)

    def maintenance_stop_owned_live_view(self, restore_token: str | None = None) -> LiveViewStartRequest | bool | None:
        with self._maintenance_controls():
            if restore_token is not None and self._maintenance_restore_owner != restore_token:
                return False
            frozen = self._maintenance_stop_live_view(legacy_restore=False)
            return frozen if restore_token is None else True

    def _maintenance_start_frozen_live_view(self, frozen: LiveViewStartRequest | None) -> None:
        if self._live_view_stop_unconfirmed:
            raise self._live_view_stop_error()
        if frozen is None or frozen.source == "AUTO":
            raise BridgeError("MAINTENANCE_RESTORE_UNAVAILABLE", "No frozen prior Live View source.", status_code=409)
        if self._recording is True or self._bulb_exposure_active:
            raise BridgeError("CAMERA_BUSY", "Stop recording or Bulb before restoration.", status_code=409)
        self._maintenance_stop_owned = True
        self.start_live_view(frozen)

    def maintenance_start_live_view(self, request: LiveViewStartRequest) -> None:
        with self._maintenance_controls():
            frozen = self._maintenance_restore_request
            # Consume before dispatch, including an ambiguous response or exception.
            self._maintenance_restore_request = None
            del request  # Compatibility payload cannot replace the frozen source.
            self._maintenance_start_frozen_live_view(frozen)

    def maintenance_start_owned_live_view(self, frozen: LiveViewStartRequest, restore_token: str) -> None:
        with self._maintenance_controls():
            self._maintenance_restore_dispatch = restore_token
            try:
                self._maintenance_start_frozen_live_view(frozen)
            finally:
                self._maintenance_restore_dispatch = None

    def perform_maintenance_outcome(self, operation: str, auto_power_off: bool) -> dict[str, object]:
        require_intent(operation, auto_power_off)
        if not self._lock.acquire(timeout=15.0):
            raise BridgeError("MAINTENANCE_TIMEOUT", "Maintenance lock timed out.", status_code=504)
        try:
            self._require_shutter_release_confirmed()
            if not self._initialized:
                raise BridgeError("SESSION_NOT_INITIALIZED", "Connect before maintenance.", status_code=409)
            if self._recording is True or self._bulb_exposure_active:
                raise BridgeError("CAMERA_BUSY", "Stop recording or Bulb before maintenance.", status_code=409)
            if operation != "clock-sync" and (self._live_view_active or self._live_view_stop_unconfirmed):
                raise BridgeError("LIVE_VIEW_STOP_REQUIRED", "Confirm Live View stopped before maintenance.",
                                  status_code=409)
            if operation == "clock-sync":
                operations = self._camera_clock_operations()
                if operations is None:
                    raise unsupported(CameraFeature.CAMERA_CLOCK_SYNC.value, self.engine_name)
                read, write = operations
                requested = datetime.now().astimezone().replace(microsecond=0)
                daylight = _host_daylight_saving_at(requested)
                reference = {"earliestEpochSeconds": int(requested.timestamp()) - 10,
                             "latestEpochSeconds": int(requested.timestamp()) + 10,
                             "utcOffsetMinutes": int(requested.utcoffset().total_seconds() // 60),
                             "daylightSaving": daylight}
                # Freeze exact read/write route. One write; validate the existing clock response contract.
                raw = self._request_capture_configuration_json(write.method, write.path,
                        {"datetime": format_datetime(requested), "dst": daylight}, strict_setting=True)
                self._validate_camera_clock_response(raw)
                result = response_received(self.engine_name, operation, False, reference,
                         lambda: self._maintenance_clock_sample(read.path, time.monotonic() + 15.0))
                if result["clockReadEvidence"] == "matched":
                    self._observed.add(CameraFeature.CAMERA_CLOCK_SYNC)
                return result
            if operation == "sleep":
                pair = self._read_write_setting_operations("/functions/autopoweroff")
                if pair is None:
                    raise unsupported(CameraFeature.CAMERA_SLEEP.value, self.engine_name)
                read, write = pair
                raw = self._request_capture_configuration_json("GET", read.path, strict_setting=True)
                setting = _validated_string_ability_setting(
                    raw, AUTO_POWER_OFF_SETTING_VALUES | {AUTO_POWER_OFF_IMMEDIATELY})
                if setting is None or AUTO_POWER_OFF_IMMEDIATELY not in setting["ability"]:
                    raise unsupported(CameraFeature.CAMERA_SLEEP.value, self.engine_name)
                method, path, payload, expected = write.method, write.path, {"value": AUTO_POWER_OFF_IMMEDIATELY}, 202
            else:
                selected = self._operation("POST", "/functions/sensorcleaning")
                if selected is None:
                    raise unsupported(CameraFeature.SENSOR_CLEANING.value, self.engine_name)
                method, path, payload, expected = selected.method, selected.path, {"autopoweroff": auto_power_off}, 200
            response = self._request(method, path, payload, max_bytes=65536)
            length = response.headers.get("content-length")
            if (response.status != expected or "content-range" in response.headers or len(response.body) > 65536
                    or response.headers.get("content-encoding") not in {None, "identity"}
                    or (length is not None and (not re.fullmatch(r"0|[1-9][0-9]*", length)
                        or int(length) != len(response.body) or "transfer-encoding" in response.headers))):
                raise BridgeError("INVALID_CCAPI_RESPONSE", "Incomplete maintenance response.", status_code=502)
            # No post-action status, hidden restart, DELETE, route fallback or retries.
            self._settings_cache = None
            self._observed.add(CameraFeature.CAMERA_SLEEP if operation == "sleep" else CameraFeature.SENSOR_CLEANING)
            return response_received(self.engine_name, operation, auto_power_off)
        finally:
            self._lock.release()

    def sleep_camera(self) -> None:
        with self._lock:
            self._require_shutter_release_confirmed()
            if self._live_view_stop_unconfirmed:
                raise self._live_view_stop_error()
            self._ensure_initialized()
            self.stop_event_polling()
            if self._live_view_active:
                self._stop_live_view_locked()
            self._settings_cache = None
            self._load_settings(force=True)
            if self._camera_sleep_path is None:
                raise unsupported(
                    CameraFeature.CAMERA_SLEEP.value,
                    self.engine_name,
                    "The camera did not advertise immediately in a readable and writable Auto Power Off ability.",
                )
            self._request_ok(
                "PUT",
                self._camera_sleep_path,
                {"value": AUTO_POWER_OFF_IMMEDIATELY},
                expected_status=202,
            )
            self._settings_cache = None
            self._observed.add(CameraFeature.CAMERA_SLEEP)

    def clean_sensor(self, auto_power_off: bool) -> None:
        with self._lock:
            self._require_shutter_release_confirmed()
            if self._live_view_stop_unconfirmed:
                raise self._live_view_stop_error()
            self._ensure_initialized()
            operation = self._operation("POST", "/functions/sensorcleaning")
            if operation is None:
                raise unsupported(
                    CameraFeature.SENSOR_CLEANING.value,
                    self.engine_name,
                    "The camera did not advertise the Canon POST sensor-cleaning endpoint.",
                )
            self.stop_event_polling()
            if self._live_view_active:
                self._stop_live_view_locked()
            self._request_ok(
                operation.method,
                operation.path,
                {"autopoweroff": auto_power_off},
                expected_status=200,
            )
            self._observed.add(CameraFeature.SENSOR_CLEANING)

    def sync_camera_clock(self) -> CameraStatus:
        with self._lock:
            self._require_shutter_release_confirmed()
            self._ensure_initialized()
            operations = self._camera_clock_operations()
            if operations is None:
                raise unsupported(
                    CameraFeature.CAMERA_CLOCK_SYNC.value,
                    self.engine_name,
                    "The camera did not advertise a readable and writable CCAPI date-time endpoint "
                    "in the same API version.",
                )
            read, write = operations
            requested = datetime.now().astimezone()
            daylight = _host_daylight_saving_at(requested)
            payload = {"datetime": format_datetime(requested), "dst": daylight}
            self._validate_camera_clock_response(self._request_json(write.method, write.path, payload))
            reported, reported_daylight = self._validate_camera_clock_response(
                self._request_json(read.method, read.path)
            )
            drift = abs((reported.astimezone(UTC) - requested.astimezone(UTC)).total_seconds())
            if drift > 10 or reported_daylight != daylight:
                raise BridgeError(
                    "CAMERA_CLOCK_VERIFY_FAILED",
                    "The camera did not report the requested date, time, and daylight-saving state.",
                    status_code=502,
                    feature=CameraFeature.CAMERA_CLOCK_SYNC.value,
                    engine=self.engine_name,
                )
            self._observed.add(CameraFeature.CAMERA_CLOCK_SYNC)
            return self.status()

    @property
    def shutter_autofocus_supported(self) -> bool:
        return bool(
            self._operation("POST", "/shooting/control/shutterbutton")
            or self._operation("PUT", "/shooting/control/shutterbutton/manual")
            or self._operation("POST", "/shooting/control/shutterbutton/manual")
        )

    def capture_still(self, autofocus: bool = True) -> CameraStatus:
        with self._lock:
            self._require_shutter_release_confirmed()
            if type(autofocus) is not bool or (not autofocus and not self.shutter_autofocus_supported):
                raise unsupported(
                    CameraFeature.STILL_CAPTURE.value, self.engine_name,
                    "The camera did not advertise a shutter operation that accepts an autofocus choice.",
                )
            self._refresh_temperature_status()
            self._require_temperature_allows_still_capture()
            direct = self._operation("POST", "/shooting/control/shutterbutton")
            manual = self._operation("PUT", "/shooting/control/shutterbutton/manual") or self._operation(
                "POST", "/shooting/control/shutterbutton/manual"
            )
            if direct:
                self._command_ok(direct, {"af": autofocus})
            elif manual:
                self._guaranteed_release(
                    manual,
                    {"af": autofocus, "action": "full_press"},
                    {"af": False, "action": "release"},
                    feature=CameraFeature.STILL_CAPTURE,
                )
            else:
                raise unsupported(CameraFeature.STILL_CAPTURE.value, self.engine_name)
            self._observed.add(CameraFeature.STILL_CAPTURE)
            try:
                return self.status()
            except BridgeError as error:
                # Both the shutter command and any required release are acknowledged.
                # This code permits only read-only review, never another shutter request.
                raise BridgeError(
                    "CAPTURE_STATUS_READBACK_FAILED",
                    "The shutter command was acknowledged, but camera status could not be read. "
                    "Check recent media without taking another photo.",
                    status_code=502,
                    feature=CameraFeature.STILL_CAPTURE.value,
                    engine=self.engine_name,
                ) from error

    def half_press_shutter(self) -> CameraStatus:
        with self._lock:
            self._require_shutter_release_confirmed()
            manual = self._operation("PUT", "/shooting/control/shutterbutton/manual") or self._operation(
                "POST", "/shooting/control/shutterbutton/manual"
            )
            if manual is None:
                raise unsupported(CameraFeature.SHUTTER_HALF_PRESS.value, self.engine_name)
            self._guaranteed_release(
                manual,
                {"af": True, "action": "half_press"},
                {"af": False, "action": "release"},
                feature=CameraFeature.SHUTTER_HALF_PRESS,
                hold=HALF_PRESS_SECONDS,
            )
            self._observed.add(CameraFeature.SHUTTER_HALF_PRESS)
            return self.status()

    def start_bulb_exposure(self) -> CameraStatus:
        with self._lock:
            self._require_shutter_release_confirmed()
            if self._bulb_exposure_active:
                return self.status()
            manual = self._operation("PUT", "/shooting/control/shutterbutton/manual") or self._operation(
                "POST", "/shooting/control/shutterbutton/manual"
            )
            if manual is None:
                raise unsupported(CameraFeature.BULB_EXPOSURE.value, self.engine_name)
            baseline = self.status()
            self._require_temperature_allows_still_capture()
            # Record stop responsibility before the request can reach the camera. Never rediscover
            # or transfer this operation to a different camera session when retrying the release.
            self._bulb_release_operation = manual
            self._bulb_exposure_active = None
            self._shutter_release_unconfirmed = True
            try:
                self._command_ok(manual, {"af": False, "action": "full_press"})
            except BridgeError as error:
                try:
                    self._release_bulb_locked()
                except BridgeError as release_error:
                    raise release_error from error
                raise
            self._bulb_exposure_active = True
            self._shutter_release_unconfirmed = False
            self._bulb_start_confirmed = True
            return baseline.model_copy(update={"bulb_exposure_active": True})

    def stop_bulb_exposure(self) -> CameraStatus:
        with self._lock:
            self._require_open()
            # Keep the existing recovery route usable by older Bridge consumers. A
            # short control retries its saved stop, never a newly discovered Bulb release.
            self._release_short_control_locked()
            if self._bulb_release_operation is not None and self._release_bulb_locked():
                self._observed.add(CameraFeature.BULB_EXPOSURE)
            return self.status()

    def _release_bulb_locked(self) -> bool:
        operation = self._bulb_release_operation
        if operation is None:
            return False
        try:
            self._command_ok(operation, {"af": False, "action": "release"})
        except BridgeError as error:
            self._bulb_exposure_active = None
            self._shutter_release_unconfirmed = True
            failure = self._shutter_release_error()
            self._last_error = failure.message
            raise failure from error
        # A later status read is not part of the release acknowledgement.
        confirmed_start = self._bulb_start_confirmed
        self._bulb_start_confirmed = False
        self._bulb_release_operation = None
        self._bulb_exposure_active = False
        self._shutter_release_unconfirmed = False
        self._last_error = None
        return confirmed_start

    def _shutter_release_error(self, *, disconnected: bool = False, blocked: bool = False) -> BridgeError:
        short_control = self._short_control_release
        if short_control is not None:
            return BridgeError(
                "SHUTTER_RELEASE_UNCONFIRMED",
                (
                    "The Bridge session was closed, but the camera control stop was not confirmed. "
                    "Check and stop the camera control on the camera before reconnecting."
                    if disconnected else
                    "The shutter or autofocus may still be active because its stop was not confirmed. "
                    "Retry stopping the camera control in this session, or check the camera before disconnecting."
                ),
                status_code=409 if blocked else 502,
                feature=short_control[2].value,
                engine=self.engine_name,
            )
        message = (
            "The Bridge session was closed, but shutter release was not confirmed. "
            "Check the camera and stop the exposure on the camera before reconnecting."
            if disconnected else
            "Shutter release was not confirmed; the camera may still be exposing. "
            "Retry stopping the exposure in this session, or stop it on the camera before disconnecting."
        )
        return BridgeError(
            "SHUTTER_RELEASE_UNCONFIRMED",
            message,
            status_code=409 if blocked else 502,
            feature=CameraFeature.BULB_EXPOSURE.value,
            engine=self.engine_name,
        )

    def _require_shutter_release_confirmed(self) -> None:
        self._require_open()
        if self._shutter_release_unconfirmed:
            raise self._shutter_release_error(blocked=True)
        if self._held_autofocus_owner is not None:
            raise BridgeError(
                "AUTOFOCUS_ACTIVE", "Stop the held autofocus control before starting another camera control.",
                status_code=409, feature=CameraFeature.AUTOFOCUS.value, engine=self.engine_name,
            )

    @property
    def held_autofocus_supported(self) -> bool:
        # A manual shutter half-press is a different operation and never a held AF substitute.
        return self._operation("POST", "/shooting/control/af") is not None

    def start_autofocus(self, owner_id: str) -> HeldAutofocusState:
        with self._lock:
            self._require_open()
            if self._held_autofocus_owner == owner_id:
                if self._shutter_release_unconfirmed:
                    raise self._shutter_release_error(blocked=True)
                return HeldAutofocusState(owner_id=owner_id, active=True, stop_unconfirmed=False)
            self._require_shutter_release_confirmed()
            if owner_id in self._completed_autofocus_owners:
                raise self._focus_owner_error()
            operation = self._operation("POST", "/shooting/control/af")
            if operation is None:
                raise unsupported(CameraFeature.AUTOFOCUS.value, self.engine_name,
                                  "The camera does not advertise a dedicated held AF start/stop operation.")
            if self._bulb_release_operation is not None:
                raise BridgeError(
                    "BULB_EXPOSURE_ACTIVE", "Stop the exposure before starting held autofocus.",
                    status_code=409, feature=CameraFeature.AUTOFOCUS.value, engine=self.engine_name,
                )
            self._held_autofocus_owner = owner_id
            self._held_autofocus_active = None
            self._short_control_release = (operation, {"action": "stop"}, CameraFeature.AUTOFOCUS)
            self._shutter_release_unconfirmed = True
            try:
                self._schedule_autofocus_stop_locked(owner_id)
                self._command_ok(operation, {"action": "start"})
            except Exception as error:
                try:
                    self._release_short_control_locked()
                except BridgeError as release_error:
                    raise release_error from error
                raise
            self._held_autofocus_active = True
            self._shutter_release_unconfirmed = False
            self._observed.add(CameraFeature.AUTOFOCUS)
            # An unrelated status read must never turn an acknowledged start into a replay.
            return HeldAutofocusState(owner_id=owner_id, active=True, stop_unconfirmed=False)

    def stop_autofocus(self, owner_id: str) -> HeldAutofocusState:
        with self._lock:
            self._require_open()
            if self._held_autofocus_owner != owner_id:
                if owner_id in self._completed_autofocus_owners:
                    return HeldAutofocusState(owner_id=owner_id, active=False, stop_unconfirmed=False)
                # A stop that overtakes its start must prevent that late request
                # from pressing the camera after the user has already released.
                self._completed_autofocus_owners.append(owner_id)
                raise self._focus_owner_error()
            self._release_short_control_locked()
            return HeldAutofocusState(owner_id=owner_id, active=False, stop_unconfirmed=False)

    def _focus_owner_error(self) -> BridgeError:
        return BridgeError(
            "FOCUS_OWNER_MISMATCH", "This autofocus request does not own the held control in this session.",
            status_code=409, feature=CameraFeature.AUTOFOCUS.value, engine=self.engine_name,
        )

    def _schedule_autofocus_stop_locked(self, owner_id: str) -> None:
        def expire() -> None:
            with self._lock:
                if (
                    self._closed or self._held_autofocus_owner != owner_id
                    or self._held_autofocus_timer is not timer
                ):
                    return
                self._held_autofocus_timer = None
                # One bounded stop, never an automatic start or repeated stop loop.
                with suppress(BridgeError):
                    self._release_short_control_locked()

        timer = threading.Timer(MAX_HELD_AUTOFOCUS_SECONDS, expire)
        timer.daemon = True
        self._held_autofocus_timer = timer
        timer.start()

    def autofocus(self) -> CameraStatus:
        with self._lock:
            self._require_shutter_release_confirmed()
            operation = self._operation("POST", "/shooting/control/af")
            manual = self._operation("PUT", "/shooting/control/shutterbutton/manual") or self._operation(
                "POST", "/shooting/control/shutterbutton/manual"
            )
            if operation is not None:
                self._guaranteed_release(
                    operation,
                    {"action": "start"},
                    {"action": "stop"},
                    feature=CameraFeature.AUTOFOCUS,
                    hold=HALF_PRESS_SECONDS,
                )
            elif manual is not None:
                self._guaranteed_release(
                    manual,
                    {"af": True, "action": "half_press"},
                    {"af": False, "action": "release"},
                    feature=CameraFeature.AUTOFOCUS,
                    hold=HALF_PRESS_SECONDS,
                )
            else:
                raise unsupported(CameraFeature.AUTOFOCUS.value, self.engine_name)
            self._observed.add(CameraFeature.AUTOFOCUS)
            return self.status()

    def read_recording_observation(self) -> dict[str, object]:
        # Canon status() contains our last acknowledged assignment, not a dedicated REC read.
        # Do not invent an endpoint or consume another event owner's queue to claim freshness.
        self._require_open()
        return recording_observation(self.engine_name)

    def perform_recording_outcome(self, operation: str) -> dict[str, object]:
        require_operation(operation)
        try:
            return self._perform_recording_outcome(operation)
        except (BridgeError, OSError):
            # The implementation catches every dispatched REC failure separately.
            # Exceptions reaching here are pre-admission only, never a lost write.
            return recording_outcome(self.engine_name, operation, "not-sent")

    def _perform_recording_outcome(self, operation: str) -> dict[str, object]:
        require_operation(operation)
        with self._maintenance_controls():
            starting = operation == "start"
            if starting:
                if self._recording_stop_operation is not None:
                    raise BridgeError("RECORDING_STOP_REQUIRED", "Resolve the previous recording with Stop.",
                                      status_code=409)
                try:
                    self._require_shutter_release_confirmed()
                    self._refresh_temperature_status()
                    self._require_temperature_allows_movie_recording()
                except Exception:
                    # No REC command was admitted; do not create an unknown write.
                    return recording_outcome(self.engine_name, operation, "not-sent")
            command = ((self._recording_stop_operation or self._recording_last_stop_operation)
                       if not starting else None) or (
                self._operation("POST", "/shooting/control/recbutton") or
                self._operation("PUT", "/shooting/control/recbutton"))
            if command is None:
                raise unsupported(CameraFeature.VIDEO_RECORDING.value, self.engine_name)
            prior = self._recording_stop_operation
            # Freeze the exact advertised route before a write whose response may be lost.
            self._recording_stop_operation = command
            # Stop authorization outlives server-side duty: its response may be lost
            # or retired by the client. It never authorizes Start or another session.
            self._recording_last_stop_operation = command
            try:
                response = self._request(command.method, command.path, {"action": operation},
                                         timeout=10.0, max_bytes=32768)
                if response.status == 204:
                    if response.body:
                        raise ValueError("Nonempty recording response")
                elif response.status == 200:
                    def unique(pairs):
                        value = {}
                        for key, item in pairs:
                            if key in value:
                                raise ValueError("Duplicate recording response field")
                            value[key] = item
                        return value
                    if response.body.strip() and json.loads(response.body, object_pairs_hook=unique) != {}:
                        raise ValueError("Invalid recording response")
                else:
                    raise ValueError("Unexpected recording success status")
            except _CcapiHTTPError:
                self._recording_stop_operation = prior
                return recording_outcome(self.engine_name, operation, "rejected")
            except Exception:
                return recording_outcome(self.engine_name, operation, "unconfirmed")
            self._recording = starting  # Legacy display cache; never fresh evidence.
            self._observed.add(CameraFeature.VIDEO_RECORDING)
            if not starting:
                self._recording_stop_operation = None
            return recording_outcome(self.engine_name, operation, "response-received")

    def start_recording(self) -> CameraStatus:
        return self._set_recording(True)

    def stop_recording(self) -> CameraStatus:
        return self._set_recording(False)

    def drive_focus(self, direction: str, step: str) -> FocusResult:
        with self._lock:
            self._require_shutter_release_confirmed()
            normalized_direction = direction.strip().upper()
            normalized_step = step.strip().upper()
            step_number = {"SMALL": 1, "MEDIUM": 2, "LARGE": 3}.get(normalized_step)
            if normalized_direction not in {"NEAR", "FAR"} or step_number is None:
                raise BridgeError("INVALID_FOCUS_DRIVE", "direction and step are invalid.", status_code=422)
            operation = self._operation("POST", "/shooting/control/drivefocus")
            if operation is None:
                raise unsupported(CameraFeature.FOCUS_DRIVE.value, self.engine_name)
            self._command_ok(operation, {"value": f"{normalized_direction.lower()}{step_number}"})
            self._observed.add(CameraFeature.FOCUS_DRIVE)
            return FocusResult(accepted=True, direction=normalized_direction, step=normalized_step)

    def set_live_view_magnification(self, value: int) -> LiveViewMagnificationResult:
        with self._lock:
            self._require_shutter_release_confirmed()
            if not self._live_view_active:
                raise BridgeError(
                    "LIVE_VIEW_REQUIRED",
                    "Canon Live View magnification requires an active Live View session.",
                    status_code=409,
                    feature=CameraFeature.LIVE_VIEW_MAGNIFICATION.value,
                    engine=self.engine_name,
                )
            settings = self._load_settings()
            if self._recording is True or _setting_value(settings, MOVIE_MODE_SETTING_KEY) == "on":
                raise BridgeError(
                    "LIVE_VIEW_MAGNIFICATION_UNAVAILABLE",
                    "Canon Live View magnification is unavailable in Movie mode or while recording.",
                    status_code=409,
                    feature=CameraFeature.LIVE_VIEW_MAGNIFICATION.value,
                    engine=self.engine_name,
                )
            operations = self._live_view_magnification_operations()
            capability = self._load_live_view_magnification()
            if operations is None or capability is None:
                raise unsupported(CameraFeature.LIVE_VIEW_MAGNIFICATION.value, self.engine_name)
            _, magnifications = capability
            if value not in magnifications:
                allowed = ", ".join(f"{item}x" for item in magnifications)
                raise BridgeError(
                    "INVALID_LIVE_VIEW_MAGNIFICATION",
                    f"Canon EOS Live View magnification must be one of: {allowed}.",
                    status_code=422,
                    feature=CameraFeature.LIVE_VIEW_MAGNIFICATION.value,
                    engine=self.engine_name,
                )
            read, write = operations
            # The camera may apply the mutation even when its acknowledgement or
            # readback is lost. Retire coordinates before dispatch, never rollback.
            # This session lock also serializes geometry reads and coordinate sends.
            self._latest_live_view_geometry = None
            readers = tuple(reader for reader in (self._rtp_session, self._multipart_session) if reader is not None)
            for reader in readers:
                reader.discard_pending_frames()
            try:
                self._request_ok("PUT", write.path, {"value": str(value)})
                readback = self._parse_live_view_magnification(self._request_json("GET", read.path))
                if readback is None or readback[0] != value:
                    raise BridgeError(
                        "INVALID_CCAPI_RESPONSE",
                        "Canon Live View magnification did not match the requested value after readback.",
                        status_code=502,
                        feature=CameraFeature.LIVE_VIEW_MAGNIFICATION.value,
                        engine=self.engine_name,
                    )
                self._live_view_magnification = readback
                self._observed.add(CameraFeature.LIVE_VIEW_MAGNIFICATION)
                return LiveViewMagnificationResult(accepted=True, value=readback[0])
            finally:
                # Also retire output produced while the camera mutation was in
                # flight. A new browser generation cannot relabel that mailbox.
                for reader in readers:
                    reader.discard_pending_frames()

    def tap_focus(self, x: float, y: float) -> FocusResult:
        with self._lock:
            self._require_shutter_release_confirmed()
            operation = self._operation("PUT", "/shooting/liveview/afframeposition")
            if operation is None or not self._supports_coordinate_tap_focus():
                raise unsupported(CameraFeature.TAP_FOCUS.value, self.engine_name)
            self._ensure_live_view_geometry_for_native_stream()
            position_x, position_y = self._camera_live_view_position(x, y, CameraFeature.TAP_FOCUS)
            self._command_ok(operation, {"positionx": position_x, "positiony": position_y})
            self._observed.add(CameraFeature.TAP_FOCUS)
            return FocusResult(accepted=True, x=x, y=y)

    def click_white_balance(self, x: float, y: float) -> CameraStatus:
        with self._lock:
            self._require_shutter_release_confirmed()
            operation = self._operation("POST", "/shooting/liveview/clickwb")
            if operation is None or not self._supports_coordinate_click_white_balance():
                raise unsupported(CameraFeature.CLICK_WHITE_BALANCE.value, self.engine_name)
            self._ensure_live_view_geometry_for_native_stream()
            position_x, position_y = self._camera_live_view_position(
                x,
                y,
                CameraFeature.CLICK_WHITE_BALANCE,
            )
            self._command_ok(operation, {"positionx": position_x, "positiony": position_y})
            self._observed.add(CameraFeature.CLICK_WHITE_BALANCE)
            return self.status()

    def start_live_view(self, request: LiveViewStartRequest) -> None:
        with self._lock:
            self._require_open()
            if self._pending_live_view_stop is not None:
                if self._live_view_stop_unconfirmed:
                    raise self._live_view_stop_error()
                raise BridgeError(
                    "LIVE_VIEW_STOP_REQUIRED",
                    "Stop the current Live View before starting another source or changing its settings.",
                    status_code=409,
                    feature=CameraFeature.LIVE_VIEW.value,
                    engine=self.engine_name,
                )
            self._require_shutter_release_confirmed()
            self._maintenance_restore_owner = self._maintenance_restore_dispatch
            self._ensure_initialized()
            self._refresh_temperature_status()
            self._require_temperature_allows_live_view()
            self._latest_live_view_geometry = None
            source = request.source.upper()
            if source == "DESKTOP_BRIDGE_STREAM":
                source = "AUTO"
            if source not in {"AUTO", "CCAPI_RTP", "CCAPI_MULTIPART", "CCAPI_JPEG_POLLING"}:
                raise BridgeError("INVALID_LIVE_VIEW_SOURCE", "Unsupported CCAPI Live View source.", status_code=422)
            size = request.size.upper()
            if size not in {"SMALL", "MEDIUM", "LARGE"}:
                raise BridgeError("INVALID_LIVE_VIEW_SIZE", "Unsupported CCAPI Live View size.", status_code=422)

            jpeg_supported = self._supports_jpeg_live_view()
            multipart_supported = self._supports_multipart_live_view()
            rtp_supported = self._supports_rtp_live_view()
            candidates = (
                [
                    candidate
                    for candidate, available in (
                        ("CCAPI_RTP", rtp_supported),
                        ("CCAPI_MULTIPART", multipart_supported),
                        ("CCAPI_JPEG_POLLING", jpeg_supported),
                    )
                    if available
                ]
                if source == "AUTO"
                else [source]
            )
            failures: list[BridgeError] = []
            for selected in candidates:
                self._liveview_start_attempt_admitted = False
                try:
                    if selected == "CCAPI_RTP":
                        if not rtp_supported:
                            raise unsupported(
                                CameraFeature.LIVE_VIEW_RTP.value,
                                self.engine_name,
                                self._rtp_capability_reason(),
                            )
                        self._start_rtp_live_view(request)
                    elif selected == "CCAPI_MULTIPART":
                        if not multipart_supported:
                            raise unsupported(CameraFeature.LIVE_VIEW_MULTIPART.value, self.engine_name)
                        self._start_multipart_live_view(request, size)
                    else:
                        if not jpeg_supported:
                            raise unsupported(CameraFeature.LIVE_VIEW.value, self.engine_name)
                        self._start_jpeg_live_view(request, size)
                    return
                except BridgeError as error:
                    failures.append(error)
                    admitted = self._liveview_start_attempt_admitted
                    cleanup = ("unconfirmed" if self._pending_live_view_stop is not None else
                               "confirmed" if admitted else "not-needed")
                    if not liveview_policy({'sameOwner': True, 'sameAttempt': True,
                                            'sourceMode': source, 'terminal': True,
                                            'startAdmitted': admitted, 'stopEvidence': cleanup})['canFallback']:
                        raise
            if failures:
                raise failures[-1]
            else:
                raise unsupported(CameraFeature.LIVE_VIEW.value, self.engine_name)

    def _start_jpeg_live_view(self, request: LiveViewStartRequest, size: str) -> None:
        operations = self._jpeg_live_view_operations()
        if operations is None:
            raise unsupported(
                CameraFeature.LIVE_VIEW.value,
                self.engine_name,
                "The camera must advertise a JPEG start, frame, and explicit stop lifecycle.",
            )
        while True:
            try:
                with self._live_view_start_cleanup(
                    "CCAPI_JPEG_POLLING", operations.stop_live_view, operations.stop_payload
                ):
                    self._active_jpeg_operations = operations
                    size = self._start_ccapi_live_view(request, size, operations.start_live_view.path)
                    validate_first_jpeg(self._jpeg_live_view_frame())
                    self._live_view_active = True
                    self._active_live_view_size = size if self._live_view_size_control else None
                    self._observed.update({CameraFeature.LIVE_VIEW, CameraFeature.LIVE_VIEW_JPEG_POLLING})
                return
            except _CcapiLiveViewSizeUnsupported:
                if self._maintenance_control_active or size == "SMALL":
                    raise
                # The cleanup context confirmed the original stop before resizing.
                self._rejected_live_view_sizes.add(size)
                size = "SMALL"

    def _start_ccapi_live_view(self, request: LiveViewStartRequest, size: str, path: str) -> str:
        if self._maintenance_control_active:
            payload = {"cameradisplay": "on"}
            if self._live_view_size_control:
                payload["liveviewsize"] = size.casefold()
            self._request_ok("POST", path, payload, expected_status=204)
            self._active_live_view_size = size if self._live_view_size_control else None
            self._requested_fps = max(1, min(30, request.fps))
            return size
        try:
            self._request_ok("POST", path, {"cameradisplay": "on", "liveviewsize": size.casefold()})
            self._live_view_size_control = True
        except _CcapiHTTPError as error:
            if error.camera_status != 400:
                raise
            try:
                self._request_ok("POST", path, {"cameradisplay": "on"})
                self._live_view_size_control = False
            except _CcapiHTTPError as parameter_error:
                if parameter_error.camera_status != 400:
                    raise
                fallback_sizes = (
                    ("MEDIUM", "SMALL") if size == "LARGE" else (("SMALL",) if size == "MEDIUM" else ())
                )
                for fallback_size in fallback_sizes:
                    try:
                        self._request_ok(
                            "POST",
                            path,
                            {"cameradisplay": "on", "liveviewsize": fallback_size.casefold()},
                        )
                        self._rejected_live_view_sizes.add(size)
                        self._live_view_size_control = True
                        size = fallback_size
                        break
                    except _CcapiHTTPError as fallback_error:
                        if fallback_error.camera_status != 400:
                            raise
                        self._rejected_live_view_sizes.add(fallback_size)
                else:
                    raise error
        self._active_live_view_size = size if self._live_view_size_control else None
        self._requested_fps = max(1, min(30, request.fps))
        return size

    def _start_multipart_live_view(self, request: LiveViewStartRequest, size: str) -> None:
        operations = self._multipart_live_view_operations()
        if operations is None:
            raise unsupported(CameraFeature.LIVE_VIEW_MULTIPART.value, self.engine_name)
        with self._live_view_start_cleanup(
            "CCAPI_MULTIPART", operations.stop_live_view, operations.stop_payload, operations.close_stream
        ):
            self._active_multipart_operations = operations
            size = self._start_ccapi_live_view(request, size, operations.start_live_view.path)
            response: CcapiStreamResponse | None = None
            for attempt in range(1 if self._maintenance_control_active else len(MULTIPART_START_RETRY_DELAYS) + 1):
                response = self.transport.open_stream(
                    "GET",
                    self._url(operations.open_stream.path),
                    headers={"Accept": "multipart/x-mixed-replace", "Cache-Control": "no-cache"},
                    timeout=15.0 if self._maintenance_control_active else 60.0,
                    **({"strict_control": True, "follow_redirects": False}
                       if self._maintenance_control_active else {}),
                )
                if response.status == 200:
                    break
                status = response.status
                try:
                    payload = response.body.read(MAX_ERROR_BYTES)
                finally:
                    with suppress(Exception):
                        response.close()
                response = None
                retryable = (
                    not self._maintenance_control_active
                    and status == 503
                    and b"live view not started" in payload.lower()
                    and attempt < len(MULTIPART_START_RETRY_DELAYS)
                )
                if retryable:
                    self._sleep(MULTIPART_START_RETRY_DELAYS[attempt])
                    continue
                raise _CcapiHTTPError(
                    "GET",
                    operations.open_stream.path,
                    CcapiResponse(status, {}, payload),
                )
            assert response is not None
            try:
                boundary = parse_multipart_boundary(response.headers.get("content-type"))
                self._multipart_session = CcapiMultipartSession(response, boundary)
            except BaseException:
                with suppress(Exception):
                    response.close()
                raise
            validate_first_jpeg(self._multipart_session.wait_until_ready(timeout=15.0))
            self._multipart_session.check_usable()
            self._live_view_active = True

    def _start_rtp_live_view(self, request: LiveViewStartRequest) -> None:
        factory = self._rtp_session_factory
        destination = self._rtp_destination_address
        if factory is None or destination is None:
            raise unsupported(CameraFeature.LIVE_VIEW_RTP.value, self.engine_name, self._rtp_capability_reason())
        description_path = self._api_path("GET", "/shooting/liveview/rtpsessiondesc")
        control_path = self._api_path("POST", "/shooting/liveview/rtp")
        response = self._request("GET", description_path, max_bytes=MAX_RTP_SESSION_DESCRIPTION_BYTES)
        session: RtpLiveViewSession | None = None
        try:
            description = parse_sdp(response.body.decode("utf-8"))
            session = factory(description, destination)
            # The optional local reservation survives reconnect and SDP port changes.
            # It does not send or persist the camera identifier.
            set_decoder_owner = getattr(session, "set_decoder_owner", None)
            if callable(set_decoder_owner):
                set_decoder_owner(self.camera.id)
            session.set_target_fps(request.fps)
            session.start()
        except BaseException as error:
            if session is not None:
                with suppress(Exception):
                    session.close()
            if not isinstance(error, Exception):
                raise
            raise BridgeError(
                "CCAPI_RTP_START_FAILED",
                f"Could not prepare the Canon RTP receiver: {error}",
                status_code=502,
                feature=CameraFeature.LIVE_VIEW_RTP.value,
                engine=self.engine_name,
            ) from error
        assert session is not None
        with self._live_view_start_cleanup(
            "CCAPI_RTP", CcapiOperation("POST", control_path), {"action": "stop", "ipaddress": ""}
        ):
            self._rtp_session = session
            try:
                self._request_ok("POST", control_path, {"action": "start", "ipaddress": destination})
                session.wait_until_ready(timeout=5.0)
            except Exception as error:
                if isinstance(error, BridgeError):
                    raise
                raise BridgeError(
                    "CCAPI_RTP_START_FAILED",
                    f"Canon RTP started but no decoded video became ready: {error}",
                    status_code=502,
                    feature=CameraFeature.LIVE_VIEW_RTP.value,
                    engine=self.engine_name,
                ) from error
            self._requested_fps = max(1, min(30, request.fps))
            self._live_view_active = True
            self._observed.update({CameraFeature.LIVE_VIEW, CameraFeature.LIVE_VIEW_RTP})

    @contextmanager
    def _live_view_start_cleanup(
        self,
        source: str,
        operation: CcapiOperation,
        payload: Mapping[str, object] | None = None,
        close_stream: CcapiOperation | None = None,
    ) -> Iterator[None]:
        # Own the original stop before dispatch: a failed POST response is not
        # proof that the camera did not start. Discovery cannot replace this owner.
        self._liveview_start_attempt_admitted = True
        self._pending_live_view_stop = _CcapiLiveViewStop(
            source, operation, tuple(payload.items()) if payload is not None else None, close_stream
        )
        self._active_live_view_source = source
        try:
            yield
        except BaseException as error:
            if self._maintenance_control_active:
                self._live_view_active = False
                self._live_view_stop_unconfirmed = True
                self._close_live_view_receivers()
                raise
            try:
                self._stop_live_view_locked()
            except BaseException as stop_error:
                if not isinstance(error, Exception):
                    raise error from stop_error
                raise stop_error from error
            raise

    def stop_live_view(self) -> None:
        with self._lock:
            self._require_open()
            release_error = None
            if self._held_autofocus_owner is not None:
                try:
                    self._release_short_control_locked()
                except BridgeError as error:
                    release_error = error
            self._latest_live_view_geometry = None
            self._stop_live_view_locked()
            if release_error is not None:
                raise release_error

    def live_view_focus_info(self) -> CameraFocusInfo | None:
        with self._lock:
            self._require_open()
            if not self._live_view_active:
                raise BridgeError(
                    "LIVE_VIEW_NOT_ACTIVE", "Start camera Live View before reading focus information.",
                    status_code=409, feature=CameraFeature.LIVE_VIEW.value, engine=self.engine_name,
                )
            operation = self._operation("GET", "/shooting/liveview/flipdetail")
            if operation is None:
                raise unsupported("FOCUS_INFO", self.engine_name)
            try:
                response = self._request(
                    "GET", f"{operation.path}?kind=info",
                    headers={"Accept": "application/octet-stream", "Cache-Control": "no-cache"},
                    timeout=2.0, max_bytes=MAX_FOCUS_INFO_BYTES,
                )
                return parse_ccapi_focus_info_packet(response.body)
            except (BridgeError, ValueError, UnicodeDecodeError, RecursionError) as error:
                # Never return camera payloads, credentials, URLs, or arbitrary diagnostic strings.
                raise BridgeError(
                    "FOCUS_INFO_UNAVAILABLE", "Camera focus information could not be read or decoded.",
                    status_code=502, feature="FOCUS_INFO", engine=self.engine_name,
                ) from error

    def _stop_live_view_locked(self) -> None:
        if self._maintenance_stop_owned and not self._maintenance_control_active:
            # Explicit Retry Stop / disconnect cannot downgrade a maintenance obligation.
            with self._maintenance_controls():
                self._stop_live_view_locked()
            return
        stop = self._pending_live_view_stop
        if stop is None:
            return
        self._live_view_active = False
        self._latest_live_view_geometry = None
        try:
            self._close_live_view_receivers()
            if stop.close_stream is not None:
                # Stream teardown is best effort; Canon's general stop owns Live View.
                with suppress(Exception):
                    self._request_ok(stop.close_stream.method, stop.close_stream.path)
            self._request_ok(
                stop.operation.method, stop.operation.path,
                dict(stop.payload) if stop.payload is not None else None,
            )
        except BaseException as error:
            self._live_view_stop_unconfirmed = True
            failure = self._live_view_stop_error()
            self._last_error = failure.message
            if not isinstance(error, Exception):
                raise
            raise failure from error
        self._pending_live_view_stop = None
        self._maintenance_restore_owner = None
        self._maintenance_stop_owned = False
        self._live_view_stop_unconfirmed = False
        self._active_multipart_operations = None
        self._active_live_view_source = None
        self._active_jpeg_operations = None
        self._active_live_view_size = None

    def _close_live_view_receivers(self) -> None:
        rtp, self._rtp_session = self._rtp_session, None
        multipart, self._multipart_session = self._multipart_session, None
        for receiver in (rtp, multipart):
            if receiver is not None:
                with suppress(Exception):
                    receiver.close()

    def _live_view_stop_error(self, *, disconnected: bool = False) -> BridgeError:
        return BridgeError(
            "LIVE_VIEW_STOP_UNCONFIRMED",
            (
                "Disconnected, but the camera did not confirm Live View stopped. "
                "Check and stop Live View on the camera before reconnecting."
                if disconnected else
                "The camera did not confirm Live View stopped. Retry Stop in this session "
                "before starting another Live View source or changing its settings."
            ),
            status_code=409,
            feature=CameraFeature.LIVE_VIEW.value,
            engine=self.engine_name,
        )

    def live_view_frame(self) -> bytes:
        with self._lock:
            self._require_open()
            if not self._live_view_active:
                raise BridgeError(
                    "LIVE_VIEW_NOT_STARTED",
                    "Start Live View before requesting a frame.",
                    status_code=409,
                    feature=CameraFeature.LIVE_VIEW.value,
                    engine=self.engine_name,
                )
            source = self._active_live_view_source
            if source == "CCAPI_RTP":
                session = self._rtp_session
                if session is None:
                    raise BridgeError(
                        "CCAPI_RTP_SESSION_MISSING",
                        "Canon RTP Live View is active without a receiver session.",
                        status_code=502,
                        feature=CameraFeature.LIVE_VIEW_RTP.value,
                        engine=self.engine_name,
                    )
            elif source == "CCAPI_MULTIPART":
                session = self._multipart_session
                if session is None:
                    raise _multipart_error("Canon multipart Live View is active without a reader session.")
            else:
                return self._jpeg_live_view_frame()
        if source == "CCAPI_MULTIPART":
            try:
                frame = session.next_frame(timeout=15.0)
                with self._lock:
                    self._observed.update({CameraFeature.LIVE_VIEW, CameraFeature.LIVE_VIEW_MULTIPART})
                return frame
            except BridgeError as error:
                with self._lock:
                    self._last_error = error.message
                raise
        try:
            return session.read_frame(timeout=5.0)
        except (RtpError, OSError, RuntimeError) as error:
            with self._lock:
                self._last_error = str(error)
            raise BridgeError(
                "CCAPI_RTP_FRAME_FAILED",
                str(error),
                status_code=502,
                feature=CameraFeature.LIVE_VIEW_RTP.value,
                engine=self.engine_name,
            ) from error

    def live_view_audio(self, after_generation: int = 0, timeout: float = 1.0) -> RtpAudioChunk | None:
        with self._lock:
            self._require_open()
            session = self._rtp_session
            if not self._live_view_active or self._active_live_view_source != "CCAPI_RTP" or session is None:
                raise unsupported(
                    RTP_AUDIO_FEATURE,
                    self.engine_name,
                    "Canon RTP Live View with an advertised audio stream must be active before requesting audio.",
                )
            audio_status = getattr(session, "audio_status", {})
            if not isinstance(audio_status, dict) or not audio_status.get(
                "decodingAvailable", audio_status.get("available")
            ):
                reason = audio_status.get("reason") if isinstance(audio_status, dict) else None
                raise unsupported(RTP_AUDIO_FEATURE, self.engine_name, str(reason) if reason else None)
            reader = getattr(session, "read_audio", None)
            if not callable(reader):
                raise unsupported(RTP_AUDIO_FEATURE, self.engine_name, "The active RTP receiver has no audio path.")
        try:
            chunk = reader(after_generation=after_generation, timeout=timeout)
            with self._lock:
                if self._rtp_session is not session or not self._live_view_active or self._closed:
                    return None
            return chunk
        except (RtpError, OSError, RuntimeError) as error:
            raise BridgeError(
                "CCAPI_RTP_AUDIO_FAILED",
                str(error),
                status_code=502,
                feature=RTP_AUDIO_FEATURE,
                engine=self.engine_name,
            ) from error

    def _jpeg_live_view_frame(self) -> bytes:
        candidates = self._live_view_frame_paths()
        failures: list[str] = []
        size_error: BridgeError | None = None
        for attempt in range(len(JPEG_FRAME_BUSY_RETRY_DELAYS) + 1):
            self._frame_key += 1
            transient_busy = False
            for candidate in candidates:
                if "/shooting/liveview/flipdetail" in candidate:
                    path = candidate
                else:
                    separator = "&" if "?" in candidate else "?"
                    path = f"{candidate}{separator}t={self._frame_key}"
                try:
                    if "flipdetail" in candidate and "kind=both" in candidate:
                        self._latest_live_view_geometry = None
                    response = self._request(
                        "GET",
                        path,
                        headers={
                            "Accept": "multipart/x-mixed-replace,image/jpeg,image/*,*/*",
                            "Connection": "close",
                            "Pragma": "no-cache",
                        },
                        max_bytes=MAX_LIVE_VIEW_SCAN_BYTES,
                    )
                    if response.status != 200 or any(key.casefold() == "content-range" for key in response.headers):
                        raise BridgeError("INVALID_LIVE_VIEW_FRAME", "Live View requires a complete HTTP 200 response.",
                                          status_code=502, engine=self.engine_name)
                    content_type = response.headers.get("content-type", "")
                    if _is_text_content_type(content_type):
                        raise BridgeError(
                            "INVALID_LIVE_VIEW_FRAME",
                            f"Camera returned {content_type or 'text'} instead of image bytes.",
                            status_code=502,
                            engine=self.engine_name,
                        )
                    if "flipdetail" in candidate and "kind=both" in candidate:
                        image, geometry = _parse_detailed_live_view(response.body)
                        if geometry is not None:
                            self._latest_live_view_geometry = geometry
                        if image is None:
                            raise BridgeError(
                                "INVALID_LIVE_VIEW_FRAME",
                                "Detailed Live View response did not contain an image packet.",
                                status_code=502,
                                engine=self.engine_name,
                            )
                        return image
                    return _extract_jpeg(response.body)
                except _CcapiHTTPError as error:
                    if error.camera_status == 503 and "mode not supported" in error.message.casefold():
                        size_error = _CcapiLiveViewSizeUnsupported(candidate)
                    failures.append(f"{candidate}: {error.message}")
                    if error.camera_status == 503 and (error.camera_message or "").casefold() == "device busy":
                        transient_busy = True
                        break
                except BridgeError as error:
                    failures.append(f"{candidate}: {error.message}")
            if transient_busy and attempt < len(JPEG_FRAME_BUSY_RETRY_DELAYS):
                self._sleep(JPEG_FRAME_BUSY_RETRY_DELAYS[attempt])
                continue
            break
        if size_error is not None:
            raise size_error
        raise BridgeError(
            "INVALID_LIVE_VIEW_FRAME",
            "Live View failed on every advertised JPEG endpoint.\n" + "\n".join(f"- {item}" for item in failures),
            status_code=502,
            feature=CameraFeature.LIVE_VIEW.value,
            engine=self.engine_name,
        )

    def list_media(self, maximum_items: int | None = None) -> list[MediaItem]:
        with self._lock:
            if maximum_items is not None and maximum_items <= 0:
                raise ValueError("maximum_items must be positive when provided")
            self._ensure_initialized()
            if not self._supports("GET", "/contents"):
                raise unsupported(CameraFeature.MEDIA_BROWSER.value, self.engine_name)
            pending = deque([self._api_path("GET", "/contents")])
            visited: set[str] = set()
            media_path_groups: list[list[str]] = []
            while pending:
                raw_container = pending.popleft()
                container = self._normalize_resource(raw_container).split("?", 1)[0]
                if container in visited:
                    continue
                visited.add(container)
                media_paths: list[str] = []
                for raw_path in self._content_paths(container, maximum_items):
                    path = self._normalize_resource(raw_path).split("?", 1)[0]
                    if _is_media_path(path):
                        if path not in media_paths:
                            media_paths.append(path)
                    elif path not in visited:
                        pending.append(path)
                if media_paths:
                    media_path_groups.append(media_paths)
            media_paths = _merge_media_path_groups(media_path_groups)
            if maximum_items is not None:
                media_paths = media_paths[:maximum_items]
            items = [
                MediaItem(
                    id=_media_id(path),
                    name=path.rsplit("/", 1)[-1],
                    kind=_media_kind(path),
                    content_type=mimetypes.guess_type(path)[0] or "application/octet-stream",
                    preview_available=_supports_ccapi_display_preview(path),
                    **_media_folder_fields(path),
                )
                for path in media_paths
            ]
            if maximum_items is None:
                self._media_cache = {item.id: item for item in items}
            else:
                self._media_cache.update({item.id: item for item in items})
            self._observed.add(CameraFeature.MEDIA_BROWSER)
            return items

    def list_media_progressive(
        self,
        maximum_items: int | None = None,
        *,
        on_progress: Callable[[list[MediaItem]], None],
        cancelled: Callable[[], bool],
    ) -> list[MediaItem]:
        """Browse with the existing page ordering; cancellation stops subsequent requests.

        The active HTTP read retains its existing transport timeout. This does not
        close shared camera I/O, interrupt a camera command, or certify an inventory.
        """
        if maximum_items is not None and maximum_items <= 0:
            raise ValueError("maximum_items must be positive when provided")

        def check() -> None:
            if cancelled():
                raise BridgeError("MEDIA_LIST_CANCELLED", "Media listing was cancelled.", status_code=409)
            self._require_open()

        requests = 0

        def request(path: str) -> object:
            nonlocal requests
            check()
            if requests >= MAX_MEDIA_LIST_REQUESTS:
                raise self._listing_incomplete("camera request resource bound exceeded")
            requests += 1
            value = self._request_json("GET", path)
            check()
            return value

        check()
        while not self._lock.acquire(timeout=0.05):
            check()
        try:
            check()
            self._ensure_initialized()
            check()
            if not self._supports("GET", "/contents"):
                raise unsupported(CameraFeature.MEDIA_BROWSER.value, self.engine_name)
            pending = deque([self._api_path("GET", "/contents")])
            discovered: set[str] = set(pending)
            visited: set[str] = set()
            identities: set[str] = set()
            groups: list[list[str]] = []

            def items() -> list[MediaItem]:
                paths = _merge_media_path_groups(groups)
                if maximum_items is not None:
                    paths = paths[:maximum_items]
                return [
                    MediaItem(
                        id=_media_id(path), name=path.rsplit("/", 1)[-1], kind=_media_kind(path),
                        content_type=mimetypes.guess_type(path)[0] or "application/octet-stream",
                        preview_available=_supports_ccapi_display_preview(path), **_media_folder_fields(path),
                    )
                    for path in paths
                ]

            while pending:
                check()
                container = pending.popleft()
                if container in visited:
                    continue
                visited.add(container)
                group: list[str] = []
                groups.append(group)

                def progress(paths: list[str], target_group: list[str] = group) -> None:
                    check()
                    target_group[:] = [path for path in paths if _is_media_path(path)]
                    identities.update(target_group)
                    if len(identities) > MAX_LIST_SNAPSHOT_ITEMS:
                        raise self._listing_incomplete("media identity resource bound exceeded")
                    on_progress(items())
                    check()

                paths = self._content_paths(container, maximum_items, on_progress=progress, request=request)
                for path in paths:
                    if not _is_media_path(path) and path not in discovered:
                        if len(discovered) >= MAX_MEDIA_LIST_CONTAINERS:
                            raise self._listing_incomplete("container resource bound exceeded")
                        discovered.add(path)
                        pending.append(path)
            check()
            result = items()
            if maximum_items is None:
                self._media_cache = {item.id: item for item in result}
            else:
                self._media_cache.update({item.id: item for item in result})
            self._observed.add(CameraFeature.MEDIA_BROWSER)
            return result
        finally:
            self._lock.release()

    def list_media_strict(self, maximum_items: int = MAX_MEDIA_INVENTORY_ITEMS) -> list[MediaItem]:
        """Exhaust the camera's reachable topology, or fail without publishing partial evidence.

        This is an observation of source-reported identities, not an atomic card snapshot.
        The deadline is checked cooperatively, including between bounded read1 body reads.
        A blocking network read can overshoot by its short inactivity timeout; urllib's
        response-header parsing does not expose a cancellable whole-header deadline.
        """
        if not 1 <= maximum_items <= MAX_MEDIA_INVENTORY_ITEMS:
            raise ValueError("maximum_items must be between 1 and 1000")
        deadline = time.monotonic() + MAX_MEDIA_INVENTORY_SECONDS
        if not self._lock.acquire(timeout=MAX_MEDIA_INVENTORY_SECONDS):
            raise self._inventory_incomplete("observation deadline exceeded waiting for the camera")
        try:
            self._require_open()
            # Open sessions have already completed discovery. Never start unbudgeted
            # discovery or legacy listing as a side effect of a strict observation.
            if not self._initialized:
                raise self._inventory_incomplete("camera discovery has not completed")
            if not self._supports("GET", "/contents"):
                raise unsupported(CameraFeature.MEDIA_BROWSER.value, self.engine_name)
            requests = 0

            def request(path: str) -> object:
                nonlocal requests
                if requests >= MAX_MEDIA_INVENTORY_REQUESTS:
                    raise self._inventory_incomplete("request budget exceeded")
                requests += 1
                return self._inventory_json(path, deadline)

            root = self._inventory_path(self._api_path("GET", "/contents"))
            pending = deque([root])
            containers = {root}
            media_paths: dict[str, None] = {}
            while pending:
                self._inventory_remaining(deadline)
                container = pending.popleft()
                for paths in self._inventory_pages(container, request):
                    for path in paths:
                        self._inventory_remaining(deadline)
                        if _is_media_path(path):
                            media_paths.setdefault(path, None)
                            # Reserve a sentinel beyond the caller's output budget.
                            # Reaching the budget alone is not proof of exhaustion.
                            if len(media_paths) > maximum_items:
                                raise self._inventory_incomplete("item budget exceeded")
                        elif path not in containers:
                            if len(containers) >= MAX_MEDIA_INVENTORY_CONTAINERS:
                                raise self._inventory_incomplete("container budget exceeded")
                            containers.add(path)
                            pending.append(path)
            self._inventory_remaining(deadline)
            items = [MediaItem(
                id=_media_id(path),
                name=path.rsplit("/", 1)[-1],
                kind=_media_kind(path),
                content_type=mimetypes.guess_type(path)[0] or "application/octet-stream",
                preview_available=_supports_ccapi_display_preview(path),
                **_media_folder_fields(path),
            ) for path in media_paths]
            self._inventory_remaining(deadline)
            # Preserve metadata used by manual browsing. The returned strict items
            # deliberately carry no cached size evidence; fresh info is separate.
            for item in items:
                self._media_cache.setdefault(item.id, item)
            self._observed.add(CameraFeature.MEDIA_BROWSER)
            return items
        finally:
            self._lock.release()

    def media_info(self, media_id: str, *, fresh: bool = False) -> MediaItem:
        if fresh:
            deadline = time.monotonic() + MAX_MEDIA_INVENTORY_SECONDS
            if not self._lock.acquire(timeout=MAX_MEDIA_INVENTORY_SECONDS):
                raise self._inventory_incomplete("metadata observation deadline exceeded waiting for the camera")
            try:
                self._inventory_remaining(deadline)
                self._require_open()
                if not self._initialized:
                    raise self._inventory_incomplete("camera discovery has not completed")
                if not self._supports("GET", "/contents"):
                    raise unsupported(CameraFeature.MEDIA_BROWSER.value, self.engine_name)
                return self._media_info(media_id, fresh=True, deadline=deadline)
            finally:
                self._lock.release()
        with self._lock:
            self._ensure_initialized()
            if not self._supports("GET", "/contents"):
                raise unsupported(CameraFeature.MEDIA_BROWSER.value, self.engine_name)
            return self._media_info(media_id)

    def set_media_protection(self, media_id: str, enabled: bool) -> MediaItem:
        if type(enabled) is not bool:
            raise BridgeError(
                "INVALID_MEDIA_PROTECTION", "Media protection must be a boolean.", status_code=422,
                feature=CameraFeature.MEDIA_PROTECT.value, engine=self.engine_name,
            )
        return self._modify_media(
            media_id,
            action="protect",
            value="enable" if enabled else "disable",
            feature=CameraFeature.MEDIA_PROTECT,
            matches=lambda item: item.protected is enabled,
        )

    def set_media_rating(self, media_id: str, value: int) -> MediaItem:
        if type(value) is not int or value not in range(6):
            raise BridgeError(
                "INVALID_MEDIA_RATING",
                "Media rating must be from 0 through 5.",
                status_code=422,
                feature=CameraFeature.MEDIA_RATING.value,
                engine=self.engine_name,
            )
        return self._modify_media(
            media_id,
            action="rating",
            value="off" if value == 0 else str(value),
            feature=CameraFeature.MEDIA_RATING,
            matches=lambda item: type(item.rating) is int and item.rating == value,
        )

    def set_media_rotation(self, media_id: str, degrees: int) -> MediaItem:
        if type(degrees) is not int or degrees not in {0, 90, 180, 270}:
            raise BridgeError(
                "INVALID_MEDIA_ROTATION",
                "Media rotation must be 0, 90, 180, or 270 degrees.",
                status_code=422,
                feature=CameraFeature.MEDIA_ROTATE.value,
                engine=self.engine_name,
            )
        return self._modify_media(
            media_id,
            action="rotate",
            value=str(degrees),
            feature=CameraFeature.MEDIA_ROTATE,
            matches=lambda item: type(item.rotation_degrees) is int and item.rotation_degrees == degrees,
        )

    def set_media_archive(self, media_id: str, enabled: bool) -> MediaItem:
        if type(enabled) is not bool:
            raise BridgeError(
                "INVALID_MEDIA_ARCHIVE", "Media archive state must be a boolean.", status_code=422,
                feature=CameraFeature.MEDIA_ARCHIVE.value, engine=self.engine_name,
            )
        return self._modify_media(
            media_id,
            action="archive",
            value="enable" if enabled else "disable",
            feature=CameraFeature.MEDIA_ARCHIVE,
            matches=lambda item: item.archived is enabled,
        )

    def _media_info(self, media_id: str, *, fresh: bool = False, deadline: float | None = None) -> MediaItem:
        path = self._normalize_resource(_decode_media_id(media_id)).split("?", 1)[0]
        if fresh:
            path = self._inventory_path(_decode_media_id(media_id))
            if _media_id(path) != media_id:
                raise self._inventory_incomplete("metadata identity is not canonical")
            if not _is_media_path(path):
                raise self._inventory_incomplete("metadata identity is not a media file")
            # Invalidate before I/O too: a failed read must not leave stale positive
            # size/type evidence for a later consumer of this same session cache.
            cached = self._media_cache.get(media_id)
            if cached is not None:
                self._media_cache[media_id] = cached.model_copy(
                    update={"size_bytes": 0, "content_type": "application/octet-stream"},
                )
            value = self._inventory_json(
                f"{path}?kind=info",
                deadline if deadline is not None else time.monotonic() + MAX_MEDIA_INVENTORY_SECONDS,
            )
        else:
            response = self._request("GET", f"{path}?kind=info")
            try:
                value = json.loads(
                    response.body, object_pairs_hook=_strict_json_object, parse_constant=_reject_media_json_constant,
                )
            except (UnicodeDecodeError, ValueError, RecursionError) as error:
                raise BridgeError(
                    "INVALID_CCAPI_MEDIA_INFO", "Camera media information contained invalid or ambiguous JSON.",
                    status_code=502, feature=CameraFeature.MEDIA_BROWSER.value, engine=self.engine_name,
                ) from error
        if not isinstance(value, dict):
            raise BridgeError(
                "INVALID_CCAPI_MEDIA_INFO",
                "Camera media information was not a JSON object.",
                status_code=502,
                feature=CameraFeature.MEDIA_BROWSER.value,
                engine=self.engine_name,
            )
        # Canon kind=info may omit identity because the request names one exact
        # file. An explicit identity may never contradict that request.
        if "id" in value and (not isinstance(value["id"], str) or value["id"] != media_id):
            raise BridgeError(
                "INVALID_CCAPI_MEDIA_INFO", "Camera media information returned a conflicting media identity.",
                status_code=502, feature=CameraFeature.MEDIA_BROWSER.value, engine=self.engine_name,
            )
        base = self._media_cache.get(media_id) or MediaItem(
            id=media_id,
            name=path.rsplit("/", 1)[-1],
            kind=_media_kind(path),
            content_type=mimetypes.guess_type(path)[0] or "application/octet-stream",
            preview_available=_supports_ccapi_display_preview(path),
        )
        size = (_strict_positive_int(value.get("filesize")) or 0
                if fresh else _positive_int(value.get("filesize")) or base.size_bytes)
        # Fresh identity is bound to the canonical request, never cached type.
        identity = {"id": media_id, "name": path.rsplit("/", 1)[-1], "kind": _media_kind(path)}
        try:
            mime = declared_media_mime(value)
            if fresh:
                for key in identity:
                    if key in value:
                        if not isinstance(value[key], str) or not value[key].strip():
                            raise ValueError("Fresh media identity/type must be a nonblank string")
                        if key in ("id", "name") and value[key] != identity[key]:
                            raise ValueError("Fresh media identity changed")
                        identity[key] = value[key]
        except ValueError as error:
            raise self._inventory_incomplete(str(error)) from error
        item = base.model_copy(
            update={
                "size_bytes": size,
                **(identity if fresh else {}),
                # Null means the successful response genuinely omitted MIME (or
                # explicitly declared null). Generic is never converted to null.
                # Invalid size preserves the former fail-closed invalidation.
                **({"content_type": mime if size else "application/octet-stream"} if fresh else
                   {"content_type": mime} if any(key in value for key in MIME_ALIASES) else {}),
                "capture_time": _optional_string(value.get("lastmodifieddate")) or base.capture_time,
                "protected": _canon_protection(value.get("protect")),
                "rating": _canon_rating(value.get("rating")),
                "rotation_degrees": _canon_rotation(value.get("rotate")),
                "archived": _canon_archive(value.get("archive")),
                **{
                    field: value[alias]
                    for field, alias in (
                        ("protection_writable", "protectionWritable"), ("rating_writable", "ratingWritable"),
                        ("rotation_writable", "rotationWritable"), ("archive_writable", "archiveWritable"),
                    )
                    if type(value.get(alias)) is bool
                },
                **_media_folder_fields(path),
            }
        )
        self._media_cache[media_id] = item
        return item

    def _modify_media(
        self,
        media_id: str,
        *,
        action: str,
        value: str,
        feature: CameraFeature,
        matches: Callable[[MediaItem], bool],
    ) -> MediaItem:
        with self._lock:
            self._require_shutter_release_confirmed()
            self._ensure_initialized()
            if not self._supports_media_modify():
                raise unsupported(feature.value, self.engine_name)
            path = self._inventory_path(_decode_media_id(media_id))
            if _media_id(path) != media_id or not _is_media_path(path):
                raise BridgeError(
                    "INVALID_MEDIA_ID", "Media modification requires an exact canonical media identity.",
                    status_code=422, feature=feature.value, engine=self.engine_name,
                )
            self._request_ok("PUT", path, {"action": action, "value": value}, expected_status=200)
            latest: MediaItem | None = None
            for attempt in range(3):
                latest = self._media_info(media_id)
                if latest.id == media_id and matches(latest):
                    self._observed.add(feature)
                    return latest
                if attempt < 2:
                    self._sleep(0.1)
            raise BridgeError(
                "CCAPI_MEDIA_METADATA_NOT_APPLIED",
                f"Camera accepted media {action} but did not report the requested value.",
                status_code=502,
                feature=feature.value,
                engine=self.engine_name,
            )

    def download_media(
        self, media_id: str, *, single_attempt: bool = False, jpeg_validation: bool = False,
        cancellation: MediaCancellation | None = None,
    ) -> tuple[MediaItem, Iterator[bytes]]:
        if jpeg_validation and not single_attempt:
            raise BridgeError("INVALID_ORIGINAL_VALIDATION", "JPEG validation requires a single original GET.",
                              status_code=422)
        if cancellation is not None:
            cancellation.check()
        with self._lock:
            if cancellation is not None:
                cancellation.check()
            if single_attempt:
                self._require_open()
                if not self._initialized:
                    raise self._inventory_incomplete("camera discovery has not completed")
            else:
                self._ensure_initialized()
            if not self._supports("GET", "/contents"):
                raise unsupported(CameraFeature.MEDIA_DOWNLOAD.value, self.engine_name)
            path = self._normalize_resource(_decode_media_id(media_id)).split("?", 1)[0]
            if single_attempt:
                path = self._inventory_path(_decode_media_id(media_id))
                if _media_id(path) != media_id:
                    raise self._inventory_incomplete("original identity is not canonical")
                if not _is_media_path(path):
                    raise self._inventory_incomplete("original identity is not a media file")
            cached = self._media_cache.get(media_id)
            name = path.rsplit("/", 1)[-1]
            failures: list[str] = []
            candidates = (path,) if single_attempt else (path, f"{path}?kind=main", f"{path}?type=main")
            for candidate in candidates:
                if cancellation is not None:
                    cancellation.check()
                cancellable_open = getattr(self.transport, "open_cancellable_stream", None)
                stream_open = (cancellable_open if cancellation is not None and callable(cancellable_open)
                               else self.transport.open_stream)
                response = stream_open(
                    "GET",
                    self._url(candidate),
                    headers={"Accept": "application/octet-stream,*/*", "Cache-Control": "no-cache"},
                    timeout=600.0,
                    **({"cancellation": cancellation} if stream_open is cancellable_open else {}),
                    **({"follow_redirects": False} if single_attempt else {}),
                )
                if cancellation is not None:
                    try:
                        cancellation.check()
                    except BridgeError:
                        response.close()
                        raise
                strict_length = None
                # A downstream Range is served from the staged original. The camera GET
                # itself never asks for a range, including on the ordinary fallback path.
                if single_attempt or 200 <= response.status < 300:
                    try:
                        strict_length = self._strict_media_length(response)
                        if jpeg_validation:
                            get_all = getattr(getattr(response.body, "headers", None), "get_all", None)
                            values = get_all("Content-Type", []) if callable(get_all) else [
                                value for key, value in response.headers.items() if key.casefold() == "content-type"
                            ]
                            try:
                                validate_http_types(values)
                                if strict_length is not None and strict_length > MAX_ENCODED_BYTES:
                                    raise InvalidJpegOriginal("encoded size limit")
                            except InvalidJpegOriginal as error:
                                raise BridgeError(
                                    "MEDIA_ORIGINAL_JPEG_INVALID", "Original response MIME or size is not allowed.",
                                    status_code=502, feature=CameraFeature.MEDIA_DOWNLOAD.value,
                                ) from error
                    except BridgeError:
                        response.close()
                        raise
                if (single_attempt or 200 <= response.status < 300) and (
                    response.status != 200 or any(key.casefold() == "content-range" for key in response.headers)
                ):
                    response.close()
                    raise BridgeError(
                        "CCAPI_MEDIA_DOWNLOAD_FAILED",
                        f"The original request returned HTTP {response.status} or partial content.",
                        status_code=502,
                        feature=CameraFeature.MEDIA_DOWNLOAD.value,
                        engine=self.engine_name,
                    )
                if 200 <= response.status < 300:
                    raw_type = response.headers.get("content-type", "")
                    content_type = ((raw_type or "") if jpeg_validation else raw_type).split(";", 1)[0]
                    if _is_text_content_type(content_type):
                        try:
                            preview = response.body.read(MAX_ERROR_BYTES).decode("utf-8", errors="replace").strip()
                            failures.append(f"{candidate}: HTTP {response.status}: {preview}")
                        finally:
                            response.close()
                        continue
                    content_type = content_type or mimetypes.guess_type(name)[0] or "application/octet-stream"
                    size = strict_length if strict_length is not None else (cached.size_bytes if cached else 0)
                    if jpeg_validation and size > MAX_ENCODED_BYTES:
                        response.close()
                        raise BridgeError(
                            "MEDIA_ORIGINAL_JPEG_INVALID", "Original JPEG exceeds the encoded-size limit.",
                            status_code=502, feature=CameraFeature.MEDIA_DOWNLOAD.value,
                        )
                    item = cached or MediaItem(
                        id=media_id,
                        name=name,
                        kind=_media_kind(path),
                        content_type=content_type,
                        preview_available=_supports_ccapi_display_preview(path),
                    )
                    item = item.model_copy(update={"size_bytes": size, "content_type": content_type})

                    def stream(
                        active: CcapiStreamResponse = response,
                        expected: int | None = strict_length,
                    ) -> Iterator[bytes]:
                        with self._lock:
                            received = 0
                            try:
                                while True:
                                    if cancellation is not None:
                                        cancellation.check()
                                    chunk = active.body.read(TRANSFER_CHUNK_BYTES)
                                    if cancellation is not None:
                                        cancellation.check()
                                    if not chunk:
                                        break
                                    received += len(chunk)
                                    yield chunk
                                if cancellation is not None:
                                    cancellation.check()
                                # Empty is an invalid JPEG; a positive advertised length instead
                                # proves truncation. Neither case is a successful download.
                                if jpeg_validation and received == 0 and not expected:
                                    raise BridgeError(
                                        "MEDIA_ORIGINAL_JPEG_INVALID", "Original JPEG is empty.",
                                        status_code=502, feature=CameraFeature.MEDIA_DOWNLOAD.value,
                                    )
                                if received == 0 or (expected is not None and received != expected):
                                    raise BridgeError(
                                        "MEDIA_LENGTH_MISMATCH", "Camera did not return a complete original.",
                                        status_code=502, feature=CameraFeature.MEDIA_DOWNLOAD.value,
                                    )
                                self._observed.add(CameraFeature.MEDIA_DOWNLOAD)
                            finally:
                                active.close()

                    return item, stream()
                try:
                    preview = response.body.read(MAX_ERROR_BYTES).decode("utf-8", errors="replace").strip()
                    failures.append(f"{candidate}: HTTP {response.status}: {preview}")
                finally:
                    response.close()
            raise BridgeError(
                "CCAPI_MEDIA_DOWNLOAD_FAILED",
                f"Media download failed for '{name}'.\n" + "\n".join(f"- {item}" for item in failures),
                status_code=502,
                feature=CameraFeature.MEDIA_DOWNLOAD.value,
                engine=self.engine_name,
            )

    def media_thumbnail(self, media_id: str) -> tuple[bytes, str]:
        content, content_type = self._media_image_representation(
            media_id,
            representation="thumbnail",
            max_bytes=MAX_MEDIA_THUMBNAIL_BYTES,
            feature=CameraFeature.MEDIA_THUMBNAIL,
            label="thumbnail",
        )
        return content, content_type

    def media_preview(self, media_id: str) -> tuple[bytes, str]:
        path = self._normalize_resource(_decode_media_id(media_id)).split("?", 1)[0]
        if not _supports_ccapi_display_preview(path):
            raise BridgeError(
                "INVALID_MEDIA_PREVIEW",
                "CCAPI display preview is available only for JPEG or CR3 items.",
                status_code=422,
                feature=CameraFeature.MEDIA_PREVIEW.value,
                engine=self.engine_name,
            )
        content, content_type = self._media_image_representation(
            media_id,
            representation="display",
            max_bytes=MAX_MEDIA_PREVIEW_BYTES,
            feature=CameraFeature.MEDIA_PREVIEW,
            label="display preview",
        )
        return content, content_type

    def _media_image_representation(
        self,
        media_id: str,
        *,
        representation: str,
        max_bytes: int,
        feature: CameraFeature,
        label: str,
    ) -> tuple[bytes, str]:
        with self._lock:
            self._ensure_initialized()
            if not self._supports("GET", "/contents"):
                raise unsupported(feature.value, self.engine_name)
            path = self._normalize_resource(_decode_media_id(media_id)).split("?", 1)[0]
            parsed = urlsplit(path)
            representation_path = urlunsplit(("", "", parsed.path, urlencode({"kind": representation}), ""))
            response = self._request(
                "GET",
                representation_path,
                headers={"Accept": "image/*,application/octet-stream;q=0.5", "Cache-Control": "no-cache"},
                max_bytes=max_bytes,
            )
            if len(response.body) > max_bytes:
                raise BridgeError(
                    "CCAPI_RESPONSE_TOO_LARGE",
                    f"The camera {label} exceeded the {max_bytes}-byte safety limit.",
                    status_code=502,
                    feature=feature.value,
                    engine=self.engine_name,
                )
            content_type = response.headers.get("content-type", "").split(";", 1)[0].strip().casefold()
            detected_type = _image_content_type(response.body)
            invalid_code = (
                "INVALID_MEDIA_THUMBNAIL" if feature == CameraFeature.MEDIA_THUMBNAIL else "INVALID_MEDIA_PREVIEW"
            )
            if not response.body:
                raise BridgeError(
                    invalid_code,
                    f"Camera returned an empty media {label}.",
                    status_code=502,
                    feature=feature.value,
                    engine=self.engine_name,
                )
            if (
                _is_text_content_type(content_type)
                or _looks_like_text_payload(response.body)
                or (not content_type.startswith("image/") and detected_type is None)
            ):
                raise BridgeError(
                    invalid_code,
                    f"Camera did not return a recognized image {label}.",
                    status_code=502,
                    feature=feature.value,
                    engine=self.engine_name,
                )
            self._observed.add(feature)
            return response.body, content_type if content_type.startswith("image/") else detected_type or "image/jpeg"

    def delete_media(self, media_id: str) -> None:
        with self._lock:
            self._require_shutter_release_confirmed()
            self._ensure_initialized()
            if not self._supports_media_delete():
                raise unsupported(CameraFeature.MEDIA_DELETE.value, self.engine_name)
            path = self._normalize_resource(_decode_media_id(media_id)).split("?", 1)[0]
            self._require_open()
            response = self.transport.request("DELETE", self._url(path), max_bytes=64 * 1024)
            length = response.headers.get("content-length")
            encoding = response.headers.get("transfer-encoding")
            framing_valid = (
                length is None or (length.isdigit() and int(length) == len(response.body))
            ) and not (length is not None and encoding is not None)
            if framing_valid and response.status in {400, 401, 403, 404, 405, 409, 412, 413, 415, 422, 429}:
                # Only this DELETE invocation's complete refusal is preserved.
                # Other commands retain their existing error mapping.
                raise BridgeError(
                    "MEDIA_DELETE_REJECTED",
                    f"Camera explicitly refused deletion (HTTP {response.status}).",
                    status_code=response.status,
                    feature=CameraFeature.MEDIA_DELETE.value,
                    engine=self.engine_name,
                )
            if (
                response.status != 204
                or any(name.casefold() == "content-range" for name in response.headers)
                or not framing_valid
                or response.body
                or (length is not None and length != "0")
                or encoding is not None
            ):
                raise BridgeError(
                    "INVALID_CCAPI_RESPONSE",
                    "Camera deletion returned no unambiguous empty HTTP 204 receipt; inspect before another attempt.",
                    status_code=502,
                    feature=CameraFeature.MEDIA_DELETE.value,
                    engine=self.engine_name,
                )
            self._media_cache.pop(media_id, None)
            self._observed.add(CameraFeature.MEDIA_DELETE)

    def upload_media(
        self,
        filename: str,
        source: Path,
        size_bytes: int,
        content_type: str,
        cancelled: threading.Event | None = None,
    ) -> MediaItem:
        del filename, source, size_bytes, content_type, cancelled
        raise unsupported(CameraFeature.MEDIA_UPLOAD.value, self.engine_name)

    @property
    def requested_fps(self) -> int:
        return self._requested_fps

    @property
    def live_view_active(self) -> bool:
        return self._live_view_active

    @property
    def live_view_stop_unconfirmed(self) -> bool:
        return self._live_view_stop_unconfirmed

    @property
    def live_view_source(self) -> str | None:
        return self._active_live_view_source

    @property
    def live_view_size(self) -> str | None:
        return self._active_live_view_size

    def _temperature_restriction(self, feature: CameraFeature, message: str) -> BridgeError:
        return BridgeError(
            "CAMERA_TEMPERATURE_RESTRICTION",
            message,
            status_code=409,
            feature=feature.value,
            engine=self.engine_name,
        )

    def _refresh_temperature_status(self) -> None:
        operation = self._operation("GET", "/devicestatus/temperature")
        if operation is None:
            return
        refreshed = _temperature_status(self._first_json([operation.path]))
        if refreshed is not None:
            self._temperature_status = refreshed
            self._observed.add(CameraFeature.TEMPERATURE_STATUS)

    def _require_temperature_allows_live_view(self) -> None:
        if self._temperature_status is not None and not self._temperature_status.live_view_allowed:
            raise self._temperature_restriction(
                CameraFeature.LIVE_VIEW,
                "Live View is unavailable because the camera reported a temperature restriction.",
            )

    def _require_temperature_allows_still_capture(self) -> None:
        if self._temperature_status is not None and not self._temperature_status.still_capture_allowed:
            raise self._temperature_restriction(
                CameraFeature.STILL_CAPTURE,
                "Still capture is unavailable because the camera reported a temperature restriction.",
            )

    def _require_temperature_allows_movie_recording(self) -> None:
        if self._temperature_status is not None and not self._temperature_status.movie_recording_allowed:
            raise self._temperature_restriction(
                CameraFeature.VIDEO_RECORDING,
                "Movie recording is unavailable because the camera reported a temperature restriction.",
            )

    def _set_recording(self, recording: bool) -> CameraStatus:
        with self._lock:
            if recording:
                self._require_shutter_release_confirmed()
                self._refresh_temperature_status()
                self._require_temperature_allows_movie_recording()
            operation = self._operation("POST", "/shooting/control/recbutton") or self._operation(
                "PUT", "/shooting/control/recbutton"
            )
            if operation is None:
                raise unsupported(CameraFeature.VIDEO_RECORDING.value, self.engine_name)
            try:
                self._command_ok(operation, {"action": "start" if recording else "stop"})
            except BridgeError as error:
                if error.code not in {"CCAPI_UNREACHABLE", "CCAPI_RESPONSE_TOO_LARGE", "INVALID_CCAPI_RESPONSE"}:
                    raise
                # The request may have taken effect. A prior ACK cache is not
                # evidence that this command was rejected or recording stopped.
                raise BridgeError(
                    "RECORDING_COMMAND_UNCONFIRMED",
                    "The recording command result is unknown. Use Stop explicitly; "
                    "cached status cannot confirm that the camera stopped.",
                    status_code=502,
                    feature=CameraFeature.VIDEO_RECORDING.value,
                    engine=self.engine_name,
                ) from error
            self._recording = recording
            self._observed.add(CameraFeature.VIDEO_RECORDING)
            try:
                return self.status()
            except BridgeError as error:
                # REC was acknowledged. The caller must not mistake a later
                # status failure for a rejected command and replay that action.
                raise BridgeError(
                    "RECORDING_STATUS_READBACK_FAILED",
                    "The recording command was acknowledged, but camera status could not be read. "
                    "Read status again before starting another recording; stopping remains available.",
                    status_code=502,
                    feature=CameraFeature.VIDEO_RECORDING.value,
                    engine=self.engine_name,
                ) from error

    def _guaranteed_release(
        self,
        operation: CcapiOperation,
        press: dict[str, object],
        release: dict[str, object],
        *,
        feature: CameraFeature,
        hold: float = 0.0,
    ) -> None:
        # Responsibility belongs to this session and exact operation even if the
        # press reply is lost, discovery changes, or the compensating stop fails.
        self._short_control_release = (operation, dict(release), feature)
        self._shutter_release_unconfirmed = True
        primary: Exception | None = None
        try:
            self._command_ok(operation, press)
            if hold:
                self._sleep(hold)
        except Exception as error:
            primary = error
        try:
            self._release_short_control_locked()
        except Exception as release_error:
            if primary is not None:
                raise release_error from primary
            raise
        if primary is not None:
            raise primary

    def _release_short_control_locked(self) -> None:
        pending = self._short_control_release
        if pending is None:
            return
        timer, self._held_autofocus_timer = self._held_autofocus_timer, None
        if timer is not None:
            timer.cancel()
        operation, release, _ = pending
        try:
            self._command_ok(operation, release)
        except Exception as error:
            self._shutter_release_unconfirmed = True
            if self._held_autofocus_owner is not None:
                self._held_autofocus_active = None
            failure = self._shutter_release_error()
            self._last_error = failure.message
            raise failure from error
        # Status readback is independent of a received stop ACK.
        self._short_control_release = None
        self._shutter_release_unconfirmed = False
        if self._held_autofocus_owner is not None:
            self._completed_autofocus_owners.append(self._held_autofocus_owner)
            self._held_autofocus_owner = None
            self._held_autofocus_active = False
        self._last_error = None

    def _command_ok(self, operation: CcapiOperation, payload: dict[str, object]) -> None:
        if operation.method not in COMMAND_METHODS:
            raise BridgeError(
                "INVALID_CCAPI_OPERATION",
                f"Unsupported command method {operation.method} for {operation.path}.",
                status_code=502,
                engine=self.engine_name,
            )
        self._request_ok(operation.method, operation.path, payload)

    def _inventory_incomplete(self, reason: str) -> BridgeError:
        return BridgeError(
            "CCAPI_INVENTORY_INCOMPLETE",
            f"Camera media inventory is incomplete: {reason}.",
            status_code=502,
            feature=CameraFeature.MEDIA_BROWSER.value,
            engine=self.engine_name,
        )

    def _inventory_remaining(self, deadline: float) -> float:
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise self._inventory_incomplete("observation deadline exceeded")
        return remaining

    def _strict_media_length(self, response: CcapiStreamResponse) -> int | None:
        # HTTPMessage preserves duplicate wire headers; the compatibility
        # dictionary alone may have discarded a conflicting middle value.
        get_all = getattr(getattr(response.body, "headers", None), "get_all", None)
        values = get_all("Content-Length", []) if callable(get_all) else []
        if not values:
            values = [value for key, value in response.headers.items() if key.casefold() == "content-length"]
        if not values:
            return None
        if any(key.casefold() == "transfer-encoding" for key in response.headers):
            raise self._inventory_incomplete("ambiguous response framing")
        tokens = [part.strip(" \t") for value in values for part in value.split(",")]
        if any(not part.isascii() or not part.isdigit() or len(part) > 20 for part in tokens):
            raise self._inventory_incomplete("invalid response length")
        lengths = {int(part) for part in tokens}
        if len(lengths) != 1:
            raise self._inventory_incomplete("conflicting response lengths")
        return lengths.pop()

    def _inventory_json(self, path: str, deadline: float) -> object:
        """Strict-only bounded body reader; no retries, redirects, or legacy fallback."""
        remaining = self._inventory_remaining(deadline)
        response = self.transport.open_stream(
            "GET", self._url(path), timeout=min(MEDIA_INVENTORY_READ_TIMEOUT, remaining), follow_redirects=False,
        )
        try:
            self._inventory_remaining(deadline)
            if response.status != 200:
                raise _CcapiHTTPError("GET", path, CcapiResponse(response.status, response.headers, b""))
            if "content-range" in response.headers:
                raise self._inventory_incomplete("partial JSON response")
            declared_length = self._strict_media_length(response)
            reader = getattr(response.body, "read1", None)
            if not callable(reader):
                raise self._inventory_incomplete("transport does not support bounded body reads")
            payload = bytearray()
            while True:
                self._inventory_remaining(deadline)
                chunk = reader(min(TRANSFER_CHUNK_BYTES, MAX_JSON_BYTES + 1 - len(payload)))
                self._inventory_remaining(deadline)
                if not chunk:
                    break
                payload.extend(chunk)
                if len(payload) > MAX_JSON_BYTES:
                    raise self._inventory_incomplete("JSON response byte budget exceeded")
            if declared_length is not None and declared_length != len(payload):
                raise self._inventory_incomplete("invalid or truncated JSON response length")
            try:
                value = json.loads(
                    payload, object_pairs_hook=_strict_json_object, parse_constant=_reject_media_json_constant,
                )
            except (UnicodeDecodeError, ValueError, RecursionError) as error:
                raise self._inventory_incomplete("invalid JSON response") from error
            self._inventory_remaining(deadline)
            return value
        except (OSError, HTTPException) as error:
            raise self._inventory_incomplete("camera response interrupted or timed out") from error
        finally:
            response.close()

    def _inventory_path(self, value: object) -> str:
        if (
            not isinstance(value, str)
            or not value
            or len(value) > MAX_MEDIA_INVENTORY_PATH_CHARS
            or any(character in value for character in "?#\\")
            or any(character.isspace() or ord(character) < 32 or ord(character) == 127 for character in value)
        ):
            raise self._inventory_incomplete("invalid media identity")
        try:
            parsed = urlsplit(value)
            if parsed.username is not None or parsed.password is not None:
                raise self._inventory_incomplete("invalid media identity credentials")
            # Require canonical escapes; do not turn encoded separators, nested
            # traversal, or unreserved aliases into different apparent identities.
            if re.search(r"%(?![0-9A-F]{2})", parsed.path):
                raise self._inventory_incomplete("invalid or noncanonical media path escape")
            for escape in re.findall(r"%([0-9A-F]{2})", parsed.path):
                character = chr(int(escape, 16))
                if (
                    character in "/\\%?#-._~"
                    or character.isascii() and character.isalnum()
                    or ord(character) < 32
                    or ord(character) == 127
                ):
                    raise self._inventory_incomplete("ambiguous encoded media identity")
            path = self._normalize_resource(value)
        except ValueError as error:
            raise self._inventory_incomplete("invalid media identity URL") from error
        if not re.fullmatch(r"/ccapi/ver[0-9]+/contents(?:/[^/]+)*", path):
            raise self._inventory_incomplete("media identity is outside CCAPI contents")
        return path

    def _inventory_paths(self, value: object) -> list[str]:
        if not isinstance(value, dict) or not isinstance(value.get("path"), list):
            raise self._inventory_incomplete("invalid media path listing")
        return [self._inventory_path(path) for path in value["path"]]

    def _inventory_pages(self, container: str, request: Callable[[str], object]) -> Iterator[list[str]]:
        unsupported_count = object()
        page_info = unsupported_count
        for path in (f"{container}?kind=number", f"{container}?type=all,kind=number"):
            try:
                page_info = request(path)
                break
            except _CcapiHTTPError as error:
                if error.camera_status not in {400, 404, 405}:
                    raise
        page_count = 0
        if page_info is not unsupported_count:
            if not isinstance(page_info, dict):
                raise self._inventory_incomplete("invalid media page count response")
            if "pagenumber" in page_info:
                page_count = page_info["pagenumber"]
                if type(page_count) is not int or not 0 <= page_count <= 2**31 - 1:
                    raise self._inventory_incomplete("invalid media page count")
            else:
                # A camera may ignore kind=number and return an unpaged listing.
                self._inventory_paths(page_info)
        if page_count == 0:
            yield self._inventory_paths(request(container))
            return
        for page in range(1, page_count + 1):
            plain = f"{container}?page={page}"
            if self._media_descending_order_supported is False:
                value = request(plain)
            else:
                try:
                    value = request(f"{plain}&order=desc")
                    self._media_descending_order_supported = True
                except _CcapiHTTPError as error:
                    if error.camera_status != 400:
                        raise
                    self._media_descending_order_supported = False
                    value = request(plain)
            yield self._inventory_paths(value)

    def _listing_incomplete(self, reason: str) -> BridgeError:
        return BridgeError("MEDIA_LIST_INCOMPLETE", f"Media listing did not finish: {reason}.", status_code=502)

    def _listing_paths(self, value: object) -> list[str]:
        if not isinstance(value, dict) or not isinstance(value.get("path"), list):
            raise self._listing_incomplete("invalid media path listing")
        paths = []
        for raw in value["path"]:
            if (
                not isinstance(raw, str) or not raw.strip() or len(raw) > 4096
                or any(ord(character) < 32 or ord(character) == 127 for character in raw)
            ):
                raise self._listing_incomplete("invalid media path")
            try:
                path = self._normalize_resource(raw).split("?", 1)[0]
            except (ValueError, BridgeError) as error:
                raise self._listing_incomplete("invalid media path") from error
            if not re.fullmatch(r"/ccapi/ver[0-9]+/contents(?:/[^/]+)*", path):
                raise self._listing_incomplete("media path is outside contents")
            paths.append(path)
        return paths

    def _content_paths(
        self,
        container: str,
        maximum_media_paths: int | None = None,
        *,
        on_progress: Callable[[list[str]], None] | None = None,
        request: Callable[[str], object] | None = None,
    ) -> list[str]:
        count_paths = [f"{container}?kind=number", f"{container}?type=all,kind=number"]
        if request is None:
            page_info = self._first_json(count_paths)
        else:
            unsupported_count = object()
            page_info = unsupported_count
            for count_path in count_paths:
                try:
                    page_info = request(count_path)
                    break
                except _CcapiHTTPError as error:
                    if error.camera_status not in {400, 404, 405}:
                        raise
            if page_info is not unsupported_count:
                if not isinstance(page_info, dict):
                    raise self._listing_incomplete("invalid media page count response")
                if "pagenumber" in page_info:
                    count = page_info["pagenumber"]
                    if type(count) is not int or not 0 <= count <= MAX_MEDIA_LIST_REQUESTS:
                        raise self._listing_incomplete("invalid or excessive media page count")
                else:
                    self._listing_paths(page_info)
            else:
                page_info = None
        page_count = _integer_value(page_info, "pagenumber") or 0
        if page_count < 0:
            raise BridgeError(
                "INVALID_MEDIA_PAGE_COUNT",
                "The camera returned a negative media page count.",
                status_code=502,
                feature=CameraFeature.MEDIA_BROWSER.value,
                engine=self.engine_name,
            )
        paths: dict[str, None] = {}

        def add(value: object, *, reverse: bool) -> None:
            if request is not None:
                value = {"path": self._listing_paths(value)}
            self._add_content_paths(paths, value, reverse=reverse, max_media_paths=maximum_media_paths)
            if request is not None and len(paths) > MAX_LIST_SNAPSHOT_ITEMS + MAX_MEDIA_LIST_CONTAINERS:
                raise self._listing_incomplete("path resource bound exceeded")
            if on_progress is not None:
                on_progress(list(paths))

        if page_count <= 0:
            value = self._first_json([container], required=True) if request is None else request(container)
            add(value, reverse=False)
            return list(paths)

        first_value = self._content_page(container, 1, request=request)
        if request is not None:
            self._listing_paths(first_value)
        if self._media_descending_order_supported is False:
            pages = range(page_count, 0, -1)
            for page in pages:
                value = first_value if page == 1 else self._content_page(container, page, request=request)
                add(value, reverse=True)
                if (
                    maximum_media_paths is not None
                    and self._media_path_count(paths) >= maximum_media_paths
                ):
                    break
        else:
            add(first_value, reverse=False)
            for page in range(2, page_count + 1):
                if (
                    maximum_media_paths is not None
                    and self._media_path_count(paths) >= maximum_media_paths
                ):
                    break
                add(self._content_page(container, page, request=request), reverse=False)
        return list(paths)

    def _content_page(
        self, container: str, page: int, *, request: Callable[[str], object] | None = None
    ) -> object:
        read = request if request is not None else lambda path: self._request_json("GET", path)
        plain_path = f"{container}?page={page}"
        if self._media_descending_order_supported is False:
            return read(plain_path)
        try:
            value = read(f"{plain_path}&order=desc")
        except _CcapiHTTPError as error:
            if error.camera_status != 400:
                raise
            self._media_descending_order_supported = False
            return read(plain_path)
        self._media_descending_order_supported = True
        return value

    @staticmethod
    def _add_content_paths(
        paths: dict[str, None],
        value: object,
        *,
        reverse: bool,
        max_media_paths: int | None,
    ) -> None:
        if not isinstance(value, dict):
            return
        raw_paths = value.get("path")
        if not isinstance(raw_paths, list):
            return
        values = reversed(raw_paths) if reverse else raw_paths
        for item in values:
            if isinstance(item, str) and item:
                paths.setdefault(item, None)
                if (
                    max_media_paths is not None
                    and CcapiSession._media_path_count(paths) >= max_media_paths
                ):
                    break

    @staticmethod
    def _media_path_count(paths: dict[str, None]) -> int:
        return sum(1 for path in paths if _is_media_path(path.split("?", 1)[0]))

    def _load_settings(self, force: bool = False) -> dict[str, object]:
        if self._settings_cache is not None and not force:
            return self._settings_cache
        merged: dict[str, object] = {}
        setting_paths: dict[str, str] = {}
        self._camera_sleep_path = None
        self._observed.discard(CameraFeature.CARD_SELECTION_CONTROL)
        self._observed.discard(CameraFeature.SOUND_RECORDING_CONTROL)
        self._observed.discard(CameraFeature.SOUND_RECORDING_LEVEL_CONTROL)
        self._observed.discard(CameraFeature.FOCUS_BRACKETING_CONTROL)
        self._observed.discard(CameraFeature.MOVIE_SETTINGS_CONTROL)
        self._observed.discard(CameraFeature.DIRECTORY_CONTROL)
        for path in self._versioned_paths("/shooting/settings"):
            value = self._first_json([path])
            if not isinstance(value, dict):
                continue
            prefix = path.removesuffix("/shooting/settings")
            for raw_key, setting in value.items():
                key = SETTING_ALIASES.get(raw_key, raw_key)
                if key == DIRECTORY_SELECTION_SETTING_KEY:
                    continue
                if key not in merged:
                    merged[key] = setting
                    setting_path = f"{prefix}/shooting/settings/{raw_key}"
                    if (
                        key not in SOUND_RECORDING_ENDPOINTS
                        and key not in SOUND_RECORDING_LEVEL_SETTING_KEYS
                        and key not in DEVICE_FUNCTION_SETTING_ENDPOINTS
                        and key not in FOCUS_BRACKETING_SETTING_KEYS
                        and key not in MOVIE_SETTING_KEYS
                        and CcapiOperation("PUT", setting_path) in self._operations
                    ):
                        setting_paths[key] = setting_path
        zoom_operations = self._zoom_operations()
        if zoom_operations is not None:
            read, write = zoom_operations
            raw = self._first_json([read.path])
            zoom = _validated_zoom_setting(raw)
            if zoom is not None:
                merged[ZOOM_SETTING_KEY] = zoom
                setting_paths[ZOOM_SETTING_KEY] = write.path
        movie_mode_operations = self._movie_mode_operations()
        if movie_mode_operations is not None:
            read, write = movie_mode_operations
            movie_mode = _validated_movie_mode_setting(self._first_json([read.path]))
            if movie_mode is not None:
                merged[MOVIE_MODE_SETTING_KEY] = movie_mode
                setting_paths[MOVIE_MODE_SETTING_KEY] = write.path
        for key, suffix in CARD_SELECTION_ENDPOINTS.items():
            operations = self._card_selection_operations(suffix)
            if operations is None:
                continue
            read, write = operations
            card_selection = _validated_card_selection_setting(self._first_json([read.path]))
            if card_selection is not None:
                merged[key] = card_selection
                setting_paths[key] = write.path
                self._observed.add(CameraFeature.CARD_SELECTION_CONTROL)
        for key, (suffix, allowed_values) in DEVICE_FUNCTION_SETTING_ENDPOINTS.items():
            operations = self._read_write_setting_operations(suffix)
            if operations is None:
                continue
            read, write = operations
            setting = _validated_string_ability_setting(self._first_json([read.path]), allowed_values)
            if setting is not None:
                raw_ability = setting.get("ability")
                ability = (
                    [item for item in raw_ability if isinstance(item, str)]
                    if isinstance(raw_ability, list)
                    else []
                )
                if key == AUTO_POWER_OFF_SETTING_KEY and AUTO_POWER_OFF_IMMEDIATELY in ability:
                    self._camera_sleep_path = write.path
                setting_values = [item for item in ability if item in allowed_values - {AUTO_POWER_OFF_IMMEDIATELY}]
                current = setting.get("value")
                if len(setting_values) >= 2 and current in setting_values:
                    merged[key] = {"value": current, "ability": setting_values}
                    setting_paths[key] = write.path
        for key, (suffix, allowed_values) in SOUND_RECORDING_ENDPOINTS.items():
            operations = self._sound_recording_operations(suffix)
            if operations is None:
                continue
            read, write = operations
            setting = _validated_string_ability_setting(self._first_json([read.path]), allowed_values)
            if setting is not None:
                merged[key] = setting
                setting_paths[key] = write.path
                self._observed.add(CameraFeature.SOUND_RECORDING_CONTROL)
        for key, suffix in SOUND_RECORDING_LEVEL_ENDPOINTS.items():
            sound_operations = self._sound_recording_level_operations(suffix)
            if sound_operations is None:
                continue
            read, write = sound_operations
            sound_recording_level = _validated_integer_range_setting(self._first_json([read.path]))
            if sound_recording_level is not None:
                merged[key] = sound_recording_level
                setting_paths[key] = write.path
                self._observed.add(CameraFeature.SOUND_RECORDING_LEVEL_CONTROL)
        focus_bracketing_available = False
        for key, (suffix, allowed_values) in FOCUS_BRACKETING_STRING_ENDPOINTS.items():
            if key != FOCUS_BRACKETING_SETTING_KEY and not focus_bracketing_available:
                continue
            operations = self._read_write_setting_operations(suffix)
            if operations is None:
                continue
            read, write = operations
            setting = _validated_string_ability_setting(self._first_json([read.path]), allowed_values)
            if setting is None:
                continue
            merged[key] = setting
            setting_paths[key] = write.path
            if key == FOCUS_BRACKETING_SETTING_KEY:
                focus_bracketing_available = True
                self._observed.add(CameraFeature.FOCUS_BRACKETING_CONTROL)
        if focus_bracketing_available:
            for key, suffix in FOCUS_BRACKETING_INTEGER_ENDPOINTS.items():
                operations = self._read_write_setting_operations(suffix)
                if operations is None:
                    continue
                read, write = operations
                setting = _validated_integer_range_setting(
                    self._first_json([read.path]),
                    maximum_options=MAX_FOCUS_BRACKETING_OPTIONS,
                )
                if setting is not None:
                    merged[key] = setting
                    setting_paths[key] = write.path
        for key, (suffix, allowed_values) in MOVIE_SETTING_ENDPOINTS.items():
            operations = self._read_write_setting_operations(suffix)
            if operations is None:
                continue
            read, write = operations
            setting = _validated_string_ability_setting(self._first_json([read.path]), allowed_values)
            if setting is not None:
                merged[key] = setting
                setting_paths[key] = write.path
                self._observed.add(CameraFeature.MOVIE_SETTINGS_CONTROL)
        directory_operations = self._directory_operations()
        if directory_operations is not None:
            directory_selection = _validated_directory_selection_setting(
                self._first_json([directory_operations.read.path])
            )
            if directory_selection is not None:
                merged[DIRECTORY_SELECTION_SETTING_KEY] = directory_selection
                setting_paths[DIRECTORY_SELECTION_SETTING_KEY] = directory_operations.write.path
                self._observed.add(CameraFeature.DIRECTORY_CONTROL)
        self._settings_cache = merged
        self._setting_paths = setting_paths
        return merged

    def _load_file_naming(self, force: bool = False) -> FileNamingState | None:
        if self._file_naming_cache is not None and not force:
            return self._file_naming_cache
        self._observed.discard(CameraFeature.FILE_NAMING_CONTROL)
        operations = self._file_naming_operations()
        if operations is None:
            self._file_naming_cache = None
            return None
        responses = {
            field: self._first_json([read.path])
            for field, (read, _) in operations.values.items()
        }
        state = _validated_file_naming_state(responses)
        self._file_naming_cache = state
        if state is not None:
            self._observed.add(CameraFeature.FILE_NAMING_CONTROL)
        return state

    def _camera_settings(self, settings: dict[str, object]) -> list[CameraSetting]:
        controls: list[CameraSetting] = []
        for key, raw in settings.items():
            if key not in self._setting_paths:
                continue
            if not isinstance(raw, dict):
                continue
            if key == IMAGE_QUALITY_SETTING_KEY:
                controls.extend(_structured_image_quality_controls(raw))
                continue
            if key == WB_SHIFT_SETTING_KEY:
                controls.extend(_structured_wb_shift_controls(raw))
                continue
            value = _string_value(raw.get("value"))
            ability = raw.get("ability")
            values = list(dict.fromkeys(_string_value(item) for item in ability)) if isinstance(ability, list) else []
            values = [item for item in values if item]
            if not value or not values:
                continue
            controls.append(
                CameraSetting(
                    key=key,
                    label=SETTING_LABELS.get(key, _setting_label(key)),
                    value=value,
                    values=values,
                )
            )
        return sorted(
            controls,
            key=lambda item: (item.key not in PRIMARY_SETTING_KEYS, item.label.casefold(), item.key),
        )

    def _parse_discovery(self, value: dict[str, object], *, source: str) -> None:
        versions: set[str] = set()
        self._operations.clear()
        self._discovery_source = source
        api = value.get("api")
        if isinstance(api, list):
            for item in api:
                if isinstance(item, str) and (match := re.search(r"/ccapi/(ver\d+)(?:/|$)", item)):
                    versions.add(match.group(1))
        for key, entries in value.items():
            if not re.fullmatch(r"ver\d+", key) or not isinstance(entries, list):
                continue
            versions.add(key)
            for entry in entries:
                if not isinstance(entry, dict):
                    continue
                path = self._advertised_operation_path(key, entry)
                if path is None:
                    continue
                for method in HTTP_METHODS:
                    if _method_supported(entry.get(method.casefold())):
                        self._operations.add(CcapiOperation(method, path))
        version_value = value.get("version")
        if isinstance(version_value, str) and re.fullmatch(r"ver\d+", version_value):
            versions.add(version_value)
        if not versions:
            versions.add("ver100")
        ordered = sorted(versions, key=_version_number, reverse=True)
        self._api_prefixes = [f"/ccapi/{version}" for version in ordered]
        self._preferred_prefix = "/ccapi/ver100" if "/ccapi/ver100" in self._api_prefixes else self._api_prefixes[0]

    def _record_discovery_response(
        self,
        *,
        endpoint: str,
        outcome: str,
        response: dict[str, object],
        http_status: int | None = 200,
        operation_count: int | None = None,
    ) -> None:
        keys = sorted(
            {
                key
                for key in response
                if len(key) <= MAX_DISCOVERY_TRACE_KEY_CHARS
                and re.fullmatch(r"[A-Za-z][A-Za-z0-9_-]*", key)
            }
        )
        versions: set[str] = set()
        api = response.get("api")
        if isinstance(api, list):
            for item in api:
                if isinstance(item, str) and (match := re.search(r"/ccapi/(ver\d+)(?:/|$)", item)):
                    versions.add(match.group(1))
        versions.update(key for key in keys if re.fullmatch(r"ver\d+", key))
        version_value = response.get("version")
        if isinstance(version_value, str) and re.fullmatch(r"ver\d+", version_value):
            versions.add(version_value)
        ordered_versions = sorted(versions, key=_version_number, reverse=True)
        self._record_discovery_attempt(
            DiscoveryAttempt(
                endpoint=endpoint[:128],
                outcome=outcome[:64],
                http_status=http_status,
                response_keys=keys[:MAX_DISCOVERY_TRACE_KEYS],
                protocol_versions=ordered_versions[:MAX_DISCOVERY_TRACE_KEYS],
                advertised_operation_count=max(
                    0,
                    len(self._operations) if operation_count is None else operation_count,
                ),
                truncated=(
                    len(keys) > MAX_DISCOVERY_TRACE_KEYS
                    or len(ordered_versions) > MAX_DISCOVERY_TRACE_KEYS
                ),
            )
        )

    def _record_discovery_failure(self, endpoint: str, error: BridgeError) -> None:
        camera_status = error.camera_status if isinstance(error, _CcapiHTTPError) else None
        outcome = "HTTP_ERROR" if camera_status is not None else "REQUEST_ERROR"
        self._record_discovery_attempt(
            DiscoveryAttempt(
                endpoint=endpoint[:128],
                outcome=outcome,
                http_status=camera_status,
            )
        )

    def _record_discovery_attempt(self, attempt: DiscoveryAttempt) -> None:
        if len(self._discovery_trace) < MAX_DISCOVERY_TRACE_ATTEMPTS:
            self._discovery_trace.append(attempt)
        else:
            self._discovery_trace_truncated = True

    def _advertised_operation_path(
        self,
        version: str,
        entry: dict[str, object],
    ) -> str | None:
        for key in ("path", "url"):
            value = entry.get(key)
            if not isinstance(value, str) or not value.strip():
                continue
            try:
                parsed = urlsplit(value.strip())
            except ValueError:
                continue
            if parsed.fragment or parsed.username is not None or parsed.password is not None:
                continue
            if parsed.scheme or parsed.netloc:
                try:
                    path = self._normalize_resource(value.strip()).split("?", 1)[0]
                except (BridgeError, ValueError):
                    continue
            else:
                path = parsed.path
            if not path or any(segment in {".", ".."} for segment in path.split("/")):
                continue
            normalized = path if path.startswith("/ccapi/") else f"/ccapi/{version}/{path.lstrip('/')}"
            if normalized.startswith("/ccapi/") and "\r" not in normalized and "\n" not in normalized:
                return normalized
        return None

    def _capability_evidence(self) -> CapabilityEvidence:
        protocol_versions = [prefix.rsplit("/", 1)[-1] for prefix in self._api_prefixes]
        commands = sorted({self._evidence_command(operation) for operation in self._operations})
        filename_fields = (
            {field.value for field in FILE_NAMING_ENDPOINTS}
            if self._file_naming_cache is not None
            else set()
        )
        writable_settings = sorted(
            {
                key.replace("\r", "").replace("\n", "")[:MAX_CAPABILITY_EVIDENCE_ITEM_CHARS]
                for key in (
                    {*self._setting_paths, AUTO_POWER_OFF_SETTING_KEY}
                    if self._camera_sleep_path is not None
                    else self._setting_paths
                )
            } | filename_fields
        )
        return CapabilityEvidence(
            source=self._discovery_source[:MAX_CAPABILITY_EVIDENCE_ITEM_CHARS],
            protocol_versions=protocol_versions[:MAX_CAPABILITY_EVIDENCE_ITEMS],
            advertised_commands=commands[:MAX_CAPABILITY_EVIDENCE_ITEMS],
            writable_settings=writable_settings[:MAX_CAPABILITY_EVIDENCE_ITEMS],
            observed_features=sorted(self._observed, key=str)[:MAX_CAPABILITY_EVIDENCE_ITEMS],
            discovery_trace=list(self._discovery_trace),
            truncated=(
                len(protocol_versions) > MAX_CAPABILITY_EVIDENCE_ITEMS
                or len(commands) > MAX_CAPABILITY_EVIDENCE_ITEMS
                or len(writable_settings) > MAX_CAPABILITY_EVIDENCE_ITEMS
                or len(self._observed) > MAX_CAPABILITY_EVIDENCE_ITEMS
                or self._discovery_trace_truncated
                or any(attempt.truncated for attempt in self._discovery_trace)
            ),
        )

    @staticmethod
    def _evidence_command(operation: CcapiOperation) -> str:
        path = operation.path.split("?", 1)[0].replace("\r", "").replace("\n", "")
        return f"{operation.method} {path}"[:MAX_CAPABILITY_EVIDENCE_ITEM_CHARS]

    def _first_json(self, paths: list[str], required: bool = False) -> object | None:
        errors: list[str] = []
        for path in paths:
            try:
                return self._request_json("GET", path)
            except _CcapiHTTPError as error:
                errors.append(f"{path}: {error.message}")
        if required:
            raise BridgeError(
                "CCAPI_REQUEST_FAILED",
                "Camera request failed for every endpoint variant.\n" + "\n".join(f"- {item}" for item in errors),
                status_code=502,
                engine=self.engine_name,
            )
        return None

    def _request_json(
        self,
        method: str,
        path: str,
        payload: dict[str, object] | None = None,
        *,
        timeout: float = 15.0,
        max_bytes: int = MAX_JSON_BYTES,
    ) -> object:
        response = self._request(method, path, payload, timeout=timeout, max_bytes=max_bytes)
        try:
            return json.loads(response.body)
        except (UnicodeDecodeError, json.JSONDecodeError) as error:
            raise BridgeError(
                "INVALID_CCAPI_RESPONSE",
                f"Camera request {method} {path} returned invalid JSON.",
                status_code=502,
                engine=self.engine_name,
            ) from error

    def _request_ok(
        self,
        method: str,
        path: str,
        payload: dict[str, object] | None = None,
        *,
        timeout: float = 15.0,
        expected_status: int | None = None,
    ) -> None:
        response = self._request(method, path, payload, timeout=timeout,
                                 max_bytes=65536 if self._maintenance_control_active else MAX_JSON_BYTES)
        # A partial representation cannot acknowledge an original physical control.
        # Keep legacy success bodies/statuses and media range reads unchanged.
        control_resource = any(method == control_method and path.split("?", 1)[0].endswith(suffix)
                               for control_method, suffix in
                               _CONTROL_BODY_ROUTES + _FOCUS_CONTROL_ACK_ROUTES + _LEGACY_RECORDING_ACK_ROUTES)
        if control_resource and (response.status == 206
                                 or any(name.casefold() == "content-range" for name in response.headers)):
            raise BridgeError(
                "INVALID_CCAPI_RESPONSE", "Partial response is not a complete control acknowledgement.",
                status_code=502, engine=self.engine_name,
            )
        if self._maintenance_control_active and expected_status is None:
            expected_status = (204 if path.endswith(("/event/polling", "/shooting/liveview",
                                                    "/shooting/liveview/rtp")) else 200)
        if self._maintenance_control_active and expected_status == 204 and response.body:
            raise BridgeError("INVALID_CCAPI_RESPONSE", "Event stop response must be empty.", status_code=502)
        if expected_status is not None and response.status != expected_status:
            raise BridgeError(
                "INVALID_CCAPI_RESPONSE",
                f"Camera request {method} {path} returned HTTP {response.status}; expected HTTP {expected_status}.",
                status_code=502,
                engine=self.engine_name,
            )

    def _request(
        self,
        method: str,
        path: str,
        payload: dict[str, object] | None = None,
        *,
        headers: Mapping[str, str] | None = None,
        timeout: float = 15.0,
        max_bytes: int = MAX_JSON_BYTES,
    ) -> CcapiResponse:
        self._require_open()
        body = json.dumps(payload, separators=(",", ":")).encode() if payload is not None else None
        response = self.transport.request(
            method,
            self._url(path),
            body=body,
            headers=headers,
            timeout=timeout,
            max_bytes=max_bytes,
            **({"strict_control": True} if self._maintenance_control_active else {}),
        )
        if self._maintenance_control_active and 200 <= response.status < 300:
            length = response.headers.get("content-length")
            if ("content-range" in response.headers
                    or response.headers.get("content-encoding") not in {None, "identity"}
                    or (length is not None and (not re.fullmatch(r"0|[1-9][0-9]*", length)
                        or int(length) != len(response.body) or "transfer-encoding" in response.headers))):
                raise BridgeError("INVALID_CCAPI_RESPONSE", "Incomplete maintenance control response.", status_code=502)
        if not 200 <= response.status < 300:
            raise _CcapiHTTPError(method, path, response)
        return response

    def _camera_info(self, value: dict[str, object]) -> CameraInfo:
        return CameraInfo(
            model=_string_value(value.get("productname")) or "Canon Camera",
            serial=_string_value(value.get("serialnumber")) or "unknown",
            api=_string_value(value.get("version")) or "ccapi",
            manufacturer=_string_value(value.get("manufacturer")) or "Canon",
            device_version=_string_value(value.get("firmwareversion")),
            engine_version=ENGINE_VERSION,
        )

    def _operation(self, method: str, suffix: str) -> CcapiOperation | None:
        matches = [item for item in self._operations if item.method == method and item.path.endswith(suffix)]
        preferred = next((item for item in matches if item.path.startswith(self._preferred_prefix)), None)
        return preferred or max(matches, key=lambda item: _path_version(item.path), default=None)

    def _event_polling_operations(self) -> tuple[CcapiOperation, CcapiOperation] | None:
        gets = sorted(
            (
                operation
                for operation in self._operations
                if operation.method == "GET" and operation.path.endswith("/event/polling")
            ),
            key=lambda operation: _path_version(operation.path),
            reverse=True,
        )
        for get in gets:
            prefix = get.path.removesuffix("/event/polling")
            delete = CcapiOperation("DELETE", f"{prefix}/event/polling")
            if delete in self._operations:
                return get, delete
        return None

    def _zoom_operations(self) -> tuple[CcapiOperation, CcapiOperation] | None:
        reads = sorted(
            (
                operation
                for operation in self._operations
                if operation.method == "GET" and operation.path.endswith(ZOOM_PATH_SUFFIX)
            ),
            key=lambda operation: _path_version(operation.path),
            reverse=True,
        )
        for read in reads:
            write = CcapiOperation("POST", read.path)
            if write in self._operations:
                return read, write
        return None

    def _live_view_magnification_operations(self) -> tuple[CcapiOperation, CcapiOperation] | None:
        reads = sorted(
            (
                operation
                for operation in self._operations
                if operation.method == "GET" and operation.path.endswith(LIVE_VIEW_MAGNIFICATION_PATH_SUFFIX)
            ),
            key=lambda operation: _path_version(operation.path),
            reverse=True,
        )
        for read in reads:
            write = CcapiOperation("PUT", read.path)
            if write in self._operations:
                return read, write
        return None

    def _load_live_view_magnification(self) -> tuple[int, list[int]] | None:
        operations = self._live_view_magnification_operations()
        if operations is None:
            self._live_view_magnification = None
            self._observed.discard(CameraFeature.LIVE_VIEW_MAGNIFICATION)
            return None
        read, _ = operations
        parsed = self._parse_live_view_magnification(self._first_json([read.path]))
        if parsed is None:
            self._live_view_magnification = None
            self._observed.discard(CameraFeature.LIVE_VIEW_MAGNIFICATION)
            return None
        self._live_view_magnification = parsed
        return parsed

    @staticmethod
    def _parse_live_view_magnification(value: object) -> tuple[int, list[int]] | None:
        if not isinstance(value, dict):
            return None
        current = value.get("value")
        ability = value.get("ability")
        if not isinstance(current, str) or not isinstance(ability, list):
            return None
        if any(not isinstance(item, str) for item in ability):
            return None
        if len(ability) < 2 or len(ability) > 3 or len(ability) != len(set(ability)):
            return None
        if any(item not in {"1", "5", "10"} for item in ability):
            return None
        if "1" not in ability or current not in ability:
            return None
        return int(current), [int(item) for item in ability]

    def _movie_mode_operations(self) -> tuple[CcapiOperation, CcapiOperation] | None:
        reads = sorted(
            (
                operation
                for operation in self._operations
                if operation.method == "GET" and operation.path.endswith(MOVIE_MODE_PATH_SUFFIX)
            ),
            key=lambda operation: _path_version(operation.path),
            reverse=True,
        )
        for read in reads:
            write = CcapiOperation("POST", read.path)
            if write in self._operations:
                return read, write
        return None

    def _card_selection_operations(self, suffix: str) -> tuple[CcapiOperation, CcapiOperation] | None:
        reads = sorted(
            (
                operation
                for operation in self._operations
                if operation.method == "GET" and operation.path.endswith(suffix)
            ),
            key=lambda operation: _path_version(operation.path),
            reverse=True,
        )
        for read in reads:
            write = CcapiOperation("PUT", read.path)
            if write in self._operations:
                return read, write
        return None

    def _sound_recording_level_operations(self, suffix: str) -> tuple[CcapiOperation, CcapiOperation] | None:
        reads = sorted(
            (
                operation
                for operation in self._operations
                if operation.method == "GET" and operation.path.endswith(suffix)
            ),
            key=lambda operation: _path_version(operation.path),
            reverse=True,
        )
        for read in reads:
            write = CcapiOperation("PUT", read.path)
            if write in self._operations:
                return read, write
        return None

    def _sound_recording_operations(self, suffix: str) -> tuple[CcapiOperation, CcapiOperation] | None:
        reads = sorted(
            (
                operation
                for operation in self._operations
                if operation.method == "GET" and operation.path.endswith(suffix)
            ),
            key=lambda operation: _path_version(operation.path),
            reverse=True,
        )
        for read in reads:
            write = CcapiOperation("PUT", read.path)
            if write in self._operations:
                return read, write
        return None

    def _read_write_setting_operations(self, suffix: str) -> tuple[CcapiOperation, CcapiOperation] | None:
        reads = sorted(
            (
                operation
                for operation in self._operations
                if operation.method == "GET" and operation.path.endswith(suffix)
            ),
            key=lambda operation: _path_version(operation.path),
            reverse=True,
        )
        for read in reads:
            write = CcapiOperation("PUT", read.path)
            if write in self._operations:
                return read, write
        return None

    def _directory_operations(self) -> DirectoryOperations | None:
        reads = sorted(
            (
                operation
                for operation in self._operations
                if operation.method == "GET" and operation.path.endswith(DIRECTORY_SELECTION_PATH_SUFFIX)
            ),
            key=lambda operation: _path_version(operation.path),
            reverse=True,
        )
        for read in reads:
            prefix = read.path.removesuffix(DIRECTORY_SELECTION_PATH_SUFFIX)
            write = CcapiOperation("PUT", read.path)
            create = CcapiOperation("POST", f"{prefix}{DIRECTORY_CREATE_PATH_SUFFIX}")
            if write in self._operations and create in self._operations:
                return DirectoryOperations(read=read, write=write, create=create)
        return None

    def _file_naming_operations(self) -> FileNamingOperations | None:
        prefixes = sorted(self._api_prefixes, key=_path_version, reverse=True)
        for prefix in prefixes:
            values: dict[FileNamingField, tuple[CcapiOperation, CcapiOperation]] = {}
            for field, (suffix, _) in FILE_NAMING_ENDPOINTS.items():
                path = f"{prefix}{suffix}"
                read = CcapiOperation("GET", path)
                write = CcapiOperation("PUT", path)
                if read not in self._operations or write not in self._operations:
                    break
                values[field] = (read, write)
            if len(values) == len(FILE_NAMING_ENDPOINTS):
                return FileNamingOperations(values=values)
        return None

    def _camera_clock_operations(self) -> tuple[CcapiOperation, CcapiOperation] | None:
        reads = sorted(
            (
                operation
                for operation in self._operations
                if operation.method == "GET" and operation.path.endswith("/functions/datetime")
            ),
            key=lambda operation: _path_version(operation.path),
            reverse=True,
        )
        for read in reads:
            prefix = read.path.removesuffix("/functions/datetime")
            write = CcapiOperation("PUT", f"{prefix}/functions/datetime")
            if write in self._operations:
                return read, write
        return None

    def _validate_camera_clock_response(self, value: object) -> tuple[datetime, bool]:
        if not isinstance(value, dict) or not isinstance(value.get("datetime"), str) or not isinstance(
            value.get("dst"), bool
        ):
            raise BridgeError(
                "INVALID_CCAPI_RESPONSE",
                "Canon date-time response must contain RFC 1123 datetime and boolean dst fields.",
                status_code=502,
                feature=CameraFeature.CAMERA_CLOCK_SYNC.value,
                engine=self.engine_name,
            )
        try:
            parsed = parsedate_to_datetime(value["datetime"])
        except (TypeError, ValueError) as error:
            raise BridgeError(
                "INVALID_CCAPI_RESPONSE",
                "Canon date-time response contains an invalid RFC 1123 value.",
                status_code=502,
                feature=CameraFeature.CAMERA_CLOCK_SYNC.value,
                engine=self.engine_name,
            ) from error
        if parsed.tzinfo is None:
            raise BridgeError(
                "INVALID_CCAPI_RESPONSE",
                "Canon date-time response is missing a UTC offset.",
                status_code=502,
                feature=CameraFeature.CAMERA_CLOCK_SYNC.value,
                engine=self.engine_name,
            )
        return parsed, value["dst"]

    def _live_view_frame_paths(self) -> list[str]:
        candidates: list[str] = []
        jpeg_operations = self._active_jpeg_operations or self._jpeg_live_view_operations()
        frame_paths = jpeg_operations.frame_paths if jpeg_operations is not None else ()
        flip = next((path for path in frame_paths if path.endswith("/shooting/liveview/flip")), None)
        flip_detail = next((path for path in frame_paths if path.endswith("/shooting/liveview/flipdetail")), None)
        live_view = next((path for path in frame_paths if path.endswith("/shooting/liveview")), None)
        if flip_detail and self._needs_live_view_geometry():
            candidates.append(f"{flip_detail}?kind=both")
        if flip:
            candidates.append(flip)
        if flip_detail:
            candidates.append(f"{flip_detail}?kind=image")
        if live_view:
            candidates.append(live_view)
        return candidates

    def _supports_jpeg_live_view(self) -> bool:
        return self._jpeg_live_view_operations() is not None

    def _jpeg_live_view_operations(self) -> CcapiJpegOperations | None:
        starts = sorted(
            (
                operation
                for operation in self._operations
                if operation.method == "POST" and operation.path.endswith("/shooting/liveview")
            ),
            key=lambda operation: _path_version(operation.path),
            reverse=True,
        )
        has_frame = any(
            self._operation("GET", suffix)
            for suffix in (
                "/shooting/liveview/flip",
                "/shooting/liveview/flipdetail",
                "/shooting/liveview",
            )
        )
        if not has_frame:
            return None
        for start in starts:
            delete = CcapiOperation("DELETE", start.path)
            stop_payload = None if delete in self._operations else {"cameradisplay": "on", "liveviewsize": "off"}
            prefix = start.path.removesuffix("/shooting/liveview")
            frame_paths = tuple(
                f"{prefix}{suffix}"
                for suffix in (
                    "/shooting/liveview/flip",
                    "/shooting/liveview/flipdetail",
                    "/shooting/liveview",
                )
                if CcapiOperation("GET", f"{prefix}{suffix}") in self._operations
            )
            if not frame_paths:
                continue
            return CcapiJpegOperations(
                start_live_view=start,
                stop_live_view=delete if stop_payload is None else start,
                frame_paths=frame_paths,
                stop_payload=stop_payload,
            )
        return None

    def _multipart_live_view_operations(self) -> CcapiMultipartOperations | None:
        reads = sorted(
            (
                operation
                for operation in self._operations
                if operation.method == "GET" and operation.path.endswith("/shooting/liveview/multipart")
            ),
            key=lambda operation: _path_version(operation.path),
            reverse=True,
        )
        for read in reads:
            prefix = read.path.removesuffix("/shooting/liveview/multipart")
            start = CcapiOperation("POST", f"{prefix}/shooting/liveview")
            delete = CcapiOperation("DELETE", start.path)
            operations = CcapiMultipartOperations(
                start_live_view=start,
                stop_live_view=delete if delete in self._operations else start,
                open_stream=read,
                close_stream=CcapiOperation("DELETE", read.path),
                stop_payload=(
                    None
                    if delete in self._operations
                    else {"cameradisplay": "on", "liveviewsize": "off"}
                ),
            )
            if {
                operations.start_live_view,
                operations.close_stream,
            }.issubset(self._operations) and operations.stop_live_view in self._operations:
                return operations
        return None

    def _supports_multipart_live_view(self) -> bool:
        return self._multipart_live_view_operations() is not None

    def _supports_rtp_live_view(self) -> bool:
        return bool(
            self._supports("GET", "/shooting/liveview/rtpsessiondesc")
            and self._supports("POST", "/shooting/liveview/rtp")
            and self._rtp_destination_address
            and self._rtp_session_factory
        )

    def _rtp_capability_reason(self) -> str:
        if not self._supports("GET", "/shooting/liveview/rtpsessiondesc") or not self._supports(
            "POST", "/shooting/liveview/rtp"
        ):
            return "The camera did not advertise the verified Canon CCAPI RTP endpoints."
        if self._rtp_session_factory is None:
            return "The desktop PyAV H.264 decoder is unavailable. Reinstall the bridge runtime dependencies."
        if self._rtp_destination_address is None:
            return "No routed local IPv4 address is available for the camera to send Canon RTP video to."
        return "Canon CCAPI RTP H.264 Live View is available."

    def _ensure_live_view_geometry_for_native_stream(self) -> None:
        if (
            self._active_live_view_source not in {"CCAPI_RTP", "CCAPI_MULTIPART"}
            or self._latest_live_view_geometry is not None
        ):
            return
        detail = self._operation("GET", "/shooting/liveview/flipdetail")
        if detail is None:
            return
        response = self._request(
            "GET",
            f"{detail.path}?kind=both",
            headers={"Accept": "application/octet-stream,*/*", "Cache-Control": "no-cache"},
            max_bytes=MAX_LIVE_VIEW_SCAN_BYTES,
        )
        if response.status != 200 or any(key.casefold() == "content-range" for key in response.headers):
            raise BridgeError(
                "LIVE_VIEW_COORDINATES_UNAVAILABLE",
                "Canon image position metadata requires a complete HTTP 200 response.",
                status_code=409,
                engine=self.engine_name,
            )
        _, geometry = _parse_detailed_live_view(response.body)
        if geometry is None:
            raise BridgeError(
                "LIVE_VIEW_COORDINATES_UNAVAILABLE",
                "Detailed Live View did not contain Canon image position metadata.",
                status_code=409,
                engine=self.engine_name,
            )
        self._latest_live_view_geometry = geometry

    def _supports_coordinate_tap_focus(self) -> bool:
        return bool(
            self._operation("PUT", "/shooting/liveview/afframeposition")
            and self._operation("GET", "/shooting/liveview/flipdetail")
            and (
                self._supports_jpeg_live_view()
                or self._supports_multipart_live_view()
                or self._supports_rtp_live_view()
            )
        )

    def _supports_coordinate_click_white_balance(self) -> bool:
        return bool(
            self._operation("POST", "/shooting/liveview/clickwb")
            and self._operation("GET", "/shooting/liveview/flipdetail")
            and (
                self._supports_jpeg_live_view()
                or self._supports_multipart_live_view()
                or self._supports_rtp_live_view()
            )
        )

    def _needs_live_view_geometry(self) -> bool:
        return self._supports_coordinate_tap_focus() or self._supports_coordinate_click_white_balance()

    def _camera_live_view_position(
        self,
        x: float,
        y: float,
        feature: CameraFeature,
    ) -> tuple[int, int]:
        if not 0 <= x <= 1 or not 0 <= y <= 1:
            raise BridgeError(
                "INVALID_LIVE_VIEW_POSITION",
                "Live View coordinates must be normalized from 0 through 1.",
                status_code=422,
                feature=feature.value,
                engine=self.engine_name,
            )
        geometry = self._latest_live_view_geometry
        if geometry is None:
            raise BridgeError(
                "LIVE_VIEW_COORDINATES_UNAVAILABLE",
                "A detailed Live View frame with Canon image position metadata is required before this command.",
                status_code=409,
                feature=feature.value,
                engine=self.engine_name,
            )
        return geometry.camera_position(x, y)

    def _supports(self, method: str, suffix: str) -> bool:
        return any(item.method == method and item.path.endswith(suffix) for item in self._operations)

    def _supports_media_delete(self) -> bool:
        return any(
            item.method == "DELETE" and (item.path.endswith("/contents") or "/contents/" in item.path)
            for item in self._operations
        )

    def _supports_media_modify(self) -> bool:
        return any(
            item.method == "PUT" and (item.path.endswith("/contents") or "/contents/" in item.path)
            for item in self._operations
        )

    def _api_path(self, method: str, suffix: str) -> str:
        matches = [item for item in self._operations if item.method == method and item.path.endswith(suffix)]
        preferred = next((item for item in matches if item.path.startswith(self._preferred_prefix)), None)
        selected = preferred or max(matches, key=lambda item: _path_version(item.path), default=None)
        return selected.path if selected else f"{self._preferred_prefix}{suffix}"

    def _versioned_paths(self, suffix: str) -> list[str]:
        return [f"{prefix}{suffix}" for prefix in self._api_prefixes]

    def _normalize_resource(self, value: str) -> str:
        parsed = urlsplit(value)
        if parsed.scheme or parsed.netloc:
            camera = urlsplit(self.base_url)
            if (
                parsed.scheme.casefold() != camera.scheme.casefold()
                or (parsed.hostname or "").casefold() != (camera.hostname or "").casefold()
                or _effective_port(parsed) != _effective_port(camera)
            ):
                raise BridgeError(
                    "INVALID_CAMERA_RESOURCE",
                    "Camera returned a media URL outside the active camera origin.",
                    status_code=502,
                    engine=self.engine_name,
                )
        decoded_segments = unquote(parsed.path).split("/")
        if (
            parsed.fragment
            or any(segment in {".", ".."} for segment in decoded_segments)
            or not parsed.path.startswith("/ccapi/")
        ):
            raise BridgeError(
                "INVALID_CAMERA_RESOURCE",
                "Camera returned an invalid CCAPI media path.",
                status_code=502,
                engine=self.engine_name,
            )
        return urlunsplit(("", "", parsed.path, parsed.query, ""))

    def _url(self, path: str) -> str:
        if not path.startswith("/"):
            raise BridgeError("INVALID_CCAPI_PATH", "CCAPI request path must be absolute.", status_code=500)
        return f"{self.base_url}{path}"

    def _ensure_initialized(self) -> None:
        self._require_open()
        if not self._initialized:
            self.initialize()

    def _require_open(self) -> None:
        if self._closed:
            raise BridgeError(
                "SESSION_CLOSED",
                "The camera session is closed.",
                status_code=410,
                engine=self.engine_name,
            )


def normalize_base_url(value: str) -> str:
    raw = value.strip()
    try:
        parsed = urlsplit(raw)
        _ = parsed.port
    except ValueError as error:
        raise BridgeError("INVALID_CCAPI_URL", "The camera CCAPI URL has an invalid port.", status_code=422) from error
    if parsed.scheme.casefold() not in {"http", "https"} or not parsed.hostname:
        raise BridgeError(
            "INVALID_CCAPI_URL",
            "The camera CCAPI URL must use http:// or https:// and include a host.",
            status_code=422,
            engine=ENGINE_NAME,
        )
    if parsed.username is not None or parsed.password is not None:
        raise BridgeError(
            "INVALID_CCAPI_URL",
            "Enter camera credentials in the username and password fields, not in the URL.",
            status_code=422,
            engine=ENGINE_NAME,
        )
    if parsed.query or parsed.fragment or parsed.path not in {"", "/"}:
        raise BridgeError(
            "INVALID_CCAPI_URL",
            "Use only the camera origin, for example http://192.168.1.2:8080.",
            status_code=422,
            engine=ENGINE_NAME,
        )
    return urlunsplit((parsed.scheme.casefold(), parsed.netloc, "", "", ""))


def _network_error_detail(error: Exception) -> str:
    reason = getattr(error, "reason", None)
    return str(reason or error).replace("\r", " ").replace("\n", " ")[:500]


def _camera_id(base_url: str) -> str:
    encoded = base64.urlsafe_b64encode(base_url.encode()).decode().rstrip("=")
    return f"ccapi-{encoded}"


def _media_folder_fields(path: str) -> dict[str, str]:
    folder = path.rsplit("/", 1)[0]
    match = re.fullmatch(r"/ccapi/ver\d+/contents(?:/(.+))?", folder)
    if match is None:
        return {}
    return camera_folder_fields("ccapi-folder", folder, unquote(match.group(1) or "/"))


def _media_id(path: str) -> str:
    encoded = base64.urlsafe_b64encode(path.encode()).decode().rstrip("=")
    return f"ccapi:{encoded}"


def _decode_media_id(media_id: str) -> str:
    if not media_id.startswith("ccapi:"):
        raise BridgeError("INVALID_MEDIA_ID", "Media ID does not belong to CCAPI.", status_code=422)
    encoded = media_id.removeprefix("ccapi:")
    try:
        path = base64.urlsafe_b64decode(encoded + "=" * (-len(encoded) % 4)).decode()
    except (ValueError, UnicodeDecodeError) as error:
        raise BridgeError("INVALID_MEDIA_ID", "CCAPI media ID is malformed.", status_code=422) from error
    if not path.startswith("/ccapi/") or any(character in path for character in ("\x00", "\r", "\n")):
        raise BridgeError("INVALID_MEDIA_ID", "CCAPI media ID contains an invalid path.", status_code=422)
    return path


def _extract_jpeg(value: bytes) -> bytes:
    start = value.find(b"\xff\xd8")
    end = value.find(b"\xff\xd9", start + 2) if start >= 0 else -1
    if start < 0 or end < start:
        raise BridgeError(
            "INVALID_LIVE_VIEW_FRAME",
            "The camera response did not contain a complete JPEG frame.",
            status_code=502,
            engine=ENGINE_NAME,
        )
    frame = value[start : end + 2]
    if len(frame) > MAX_LIVE_VIEW_FRAME_BYTES:
        raise BridgeError(
            "INVALID_LIVE_VIEW_FRAME",
            f"The Live View JPEG exceeded {MAX_LIVE_VIEW_FRAME_BYTES} bytes.",
            status_code=502,
            engine=ENGINE_NAME,
        )
    return frame


def _parse_detailed_live_view(value: bytes) -> tuple[bytes | None, CcapiLiveViewGeometry | None]:
    offset = 0
    image: bytes | None = None
    geometry: CcapiLiveViewGeometry | None = None
    found_packet = False
    while offset + 9 <= len(value):
        if value[offset : offset + 2] != b"\xff\x00":
            break
        data_type = value[offset + 2]
        data_size = int.from_bytes(value[offset + 3 : offset + 7], byteorder="big", signed=False)
        data_start = offset + 7
        data_end = data_start + data_size
        if data_size > MAX_LIVE_VIEW_SCAN_BYTES or data_end + 2 > len(value):
            break
        if value[data_end : data_end + 2] != b"\xff\xff":
            break
        found_packet = True
        data = value[data_start:data_end]
        if data_type == 0x00:
            image = _extract_jpeg(data)
        elif data_type == 0x01:
            geometry = _parse_live_view_geometry(data)
        offset = data_end + 2
    if not found_packet:
        raise BridgeError(
            "INVALID_LIVE_VIEW_FRAME",
            "Detailed Live View response did not contain a valid Canon packet.",
            status_code=502,
            engine=ENGINE_NAME,
        )
    if offset != len(value):
        raise BridgeError(
            "INVALID_LIVE_VIEW_FRAME",
            "Detailed Live View response contained an incomplete Canon packet sequence.",
            status_code=502,
            engine=ENGINE_NAME,
        )
    return image, geometry


def _parse_live_view_geometry(value: bytes) -> CcapiLiveViewGeometry | None:
    if len(value) > MAX_JSON_BYTES:
        return None
    try:
        root = json.loads(value)
    except (UnicodeDecodeError, json.JSONDecodeError):
        return None

    def find(node: object) -> CcapiLiveViewGeometry | None:
        if not isinstance(node, dict):
            return None
        image_info = node.get("image")
        if isinstance(image_info, dict):
            keys = ("positionx", "positiony", "positionwidth", "positionheight")
            if all(isinstance(image_info.get(key), int) and not isinstance(image_info.get(key), bool) for key in keys):
                width = image_info["positionwidth"]
                height = image_info["positionheight"]
                if image_info["positionx"] >= 0 and image_info["positiony"] >= 0 and width > 0 and height > 0:
                    return CcapiLiveViewGeometry(
                        position_x=image_info["positionx"],
                        position_y=image_info["positiony"],
                        position_width=width,
                        position_height=height,
                    )
        for child in node.values():
            result = find(child)
            if result is not None:
                return result
        return None

    return find(root)


def _lens_status(value: object | None) -> LensStatus | None:
    if not isinstance(value, dict):
        return None
    mounted = value.get("mount")
    name = value.get("name")
    if not isinstance(mounted, bool) or not isinstance(name, str):
        return None
    if (
        len(name) > MAX_DEVICE_STATUS_TEXT_CHARS
        or any(ord(character) < 32 or ord(character) == 127 for character in name)
        or (mounted and not name.strip())
    ):
        return None
    return LensStatus(mounted=mounted, name=name if mounted else "")


def _recordable_status(value: object | None) -> tuple[int | None, int | None] | None:
    if not isinstance(value, dict) or "recordableshots" not in value or "remainingtime" not in value:
        return None

    def nullable_non_negative_integer(key: str) -> tuple[bool, int | None]:
        raw = value[key]
        if raw is None:
            return True, None
        if type(raw) is not int or raw < 0:
            return False, None
        return True, raw

    shots_valid, shots = nullable_non_negative_integer("recordableshots")
    time_valid, remaining_time = nullable_non_negative_integer("remainingtime")
    if not shots_valid or not time_valid:
        return None
    return shots, remaining_time


def _temperature_status(value: object | None) -> CameraTemperatureStatus | None:
    if not isinstance(value, dict) or not isinstance(value.get("status"), str):
        return None
    try:
        return CameraTemperatureStatus(value["status"])
    except ValueError:
        return None


def _battery_status(value: object | None) -> BatteryStatus:
    entries = _object_entries(value, "batterylist", "battery")
    if not entries:
        return BatteryStatus()
    battery = entries[0]
    raw_level = battery.get("level")
    level = _bounded_percent(raw_level)
    status = _string_value(battery.get("state")) or _string_value(battery.get("quality"))
    if not status:
        status = f"{level}%" if level is not None else _string_value(raw_level) or "unknown"
    return BatteryStatus(level=level, status=status)


def _storage_status(value: object | None) -> StorageStatus:
    entries = _object_entries(value, "storagelist", "storage")
    if isinstance(value, dict) and isinstance(value.get("path"), list) and value["path"]:
        return StorageStatus(available=True, devices=1)
    if not entries:
        return StorageStatus()
    usable = [item for item in entries if _storage_available(item)]
    total_values = [_first_positive(item, "maxsize", "capacity", "totalbytes", "totalsize") for item in usable]
    free_values = [_first_positive(item, "spacesize", "free", "freebytes", "freespace") for item in usable]
    image_values = [_first_positive(item, "freeimages", "remainingimages", "numberofimages") for item in usable]
    return StorageStatus(
        available=bool(usable),
        total_bytes=sum(item for item in total_values if item is not None) or None,
        free_bytes=sum(item for item in free_values if item is not None) or None,
        free_images=sum(item for item in image_values if item is not None) or None,
        devices=len(usable),
    )


def _object_entries(value: object | None, *keys: str) -> list[dict[str, object]]:
    if isinstance(value, list):
        return [item for item in value if isinstance(item, dict)]
    if not isinstance(value, dict):
        return []
    for key in keys:
        nested = value.get(key)
        if isinstance(nested, list):
            return [item for item in nested if isinstance(item, dict)]
        if isinstance(nested, dict):
            return [nested]
    return [value]


def _storage_available(value: dict[str, object]) -> bool:
    status = _string_value(value.get("status")).casefold()
    access = (_string_value(value.get("accesscapability")) or _string_value(value.get("access"))).casefold()
    if status in {"not_inserted", "none", "unavailable"}:
        return False
    if status in {"ready", "access"} or access in {"readwrite", "readonly"}:
        return True
    return _first_positive(value, "spacesize", "maxsize", "capacity", "free") is not None


def _bounded_percent(value: object) -> int | None:
    if isinstance(value, bool):
        return None
    if isinstance(value, int | float):
        return max(0, min(100, int(value)))
    text = _string_value(value).strip().casefold().removesuffix("%")
    mapped = {"full": 100, "middle": 50, "low": 20, "empty": 5}.get(text)
    if mapped is not None:
        return mapped
    try:
        return max(0, min(100, int(float(text))))
    except ValueError:
        return None


def _first_positive(value: dict[str, object], *keys: str) -> int | None:
    for key in keys:
        parsed = _positive_int(value.get(key))
        if parsed is not None:
            return parsed
    return None


def _reject_media_json_constant(value: str) -> None:
    # Python's decoder otherwise accepts NaN and infinities even in unrelated or
    # nested fields. Invalid JSON cannot prove any media observation.
    raise ValueError(f"Nonstandard JSON constant cannot provide media evidence: {value}")


def _strict_json_object(pairs: list[tuple[str, object]]) -> dict[str, object]:
    value: dict[str, object] = {}
    for key, item in pairs:
        if key in value:
            raise ValueError("Duplicate JSON keys cannot provide strict camera evidence")
        value[key] = item
    return value


def _strict_positive_int(value: object) -> int | None:
    # No boolean/float coercion or digit extraction from arbitrary camera text.
    return value if type(value) is int and value > 0 else None


def _positive_int(value: object) -> int | None:
    if isinstance(value, bool) or value is None:
        return None
    try:
        parsed = int(value)
    except (TypeError, ValueError):
        match = re.search(r"\d+", str(value).replace(",", ""))
        parsed = int(match.group()) if match else 0
    return parsed if parsed > 0 else None


def _optional_string(value: object) -> str | None:
    if not isinstance(value, str):
        return None
    normalized = value.strip()
    return normalized or None


def _canon_protection(value: object) -> bool | None:
    if not isinstance(value, str):
        return None
    if value == "enable":
        return True
    if value == "disable":
        return False
    return None


def _canon_archive(value: object) -> bool | None:
    return _canon_protection(value)


def _canon_rating(value: object) -> int | None:
    if not isinstance(value, str):
        return None
    if value == "off":
        return 0
    return int(value) if value in ("1", "2", "3", "4", "5") else None


def _canon_rotation(value: object) -> int | None:
    if not isinstance(value, str):
        return None
    return int(value) if value in ("0", "90", "180", "270") else None


def _setting_value(settings: dict[str, object], key: str) -> str | None:
    value = settings.get(key)
    return _string_value(value.get("value")) if isinstance(value, dict) else None


def _structured_image_quality_controls(raw: dict[str, object]) -> list[CameraSetting]:
    current = raw.get("value")
    ability = raw.get("ability")
    if not isinstance(current, dict) or not isinstance(ability, dict):
        return []
    controls: list[CameraSetting] = []
    for field in IMAGE_QUALITY_FIELDS:
        value = _string_value(current.get(field))
        raw_values = ability.get(field)
        values = list(dict.fromkeys(_string_value(item) for item in raw_values)) if isinstance(raw_values, list) else []
        values = [item for item in values if item]
        if value and len(values) >= 2:
            key = f"{IMAGE_QUALITY_SETTING_KEY}.{field}"
            controls.append(CameraSetting(key=key, label=SETTING_LABELS[key], value=value, values=values))
    return controls


def _structured_wb_shift_controls(raw: dict[str, object]) -> list[CameraSetting]:
    current = raw.get("value")
    ability = raw.get("ability")
    if not isinstance(current, dict) or not isinstance(ability, dict):
        return []
    if any(
        isinstance(current.get(field), bool) or not isinstance(current.get(field), int) for field in WB_SHIFT_FIELDS
    ):
        return []
    controls: list[CameraSetting] = []
    for field in WB_SHIFT_FIELDS:
        values = _bounded_integer_range_values(ability.get(field))
        current_value = current.get(field)
        assert isinstance(current_value, int) and not isinstance(current_value, bool)
        value = str(current_value)
        if len(values) >= 2 and value in values:
            key = f"{WB_SHIFT_SETTING_KEY}.{field}"
            controls.append(CameraSetting(key=key, label=SETTING_LABELS[key], value=value, values=values))
    return controls


def _bounded_integer_range_values(
    raw: object,
    *,
    maximum_options: int = MAX_STRUCTURED_SETTING_OPTIONS,
) -> list[str]:
    if not isinstance(raw, dict):
        return []
    minimum = raw.get("min")
    maximum = raw.get("max")
    step = raw.get("step")
    if any(isinstance(item, bool) or not isinstance(item, int) for item in (minimum, maximum, step)):
        return []
    assert isinstance(minimum, int) and isinstance(maximum, int) and isinstance(step, int)
    if step <= 0 or minimum > maximum:
        return []
    count = ((maximum - minimum) // step) + 1
    if count < 1 or count > maximum_options:
        return []
    return [str(minimum + index * step) for index in range(count)]


def _validated_integer_range_setting(
    raw: object,
    *,
    maximum_options: int = MAX_STRUCTURED_SETTING_OPTIONS,
) -> dict[str, object] | None:
    if not isinstance(raw, dict):
        return None
    current = raw.get("value")
    if isinstance(current, bool) or not isinstance(current, int):
        return None
    values = _bounded_integer_range_values(raw.get("ability"), maximum_options=maximum_options)
    current_value = str(current)
    if len(values) < 2 or current_value not in values:
        return None
    return {"value": current_value, "ability": values}


def _validated_zoom_setting(raw: object) -> dict[str, object] | None:
    return _validated_integer_range_setting(raw)


def _validated_movie_mode_setting(raw: object) -> dict[str, object] | None:
    if not isinstance(raw, dict):
        return None
    status = raw.get("status", raw.get("value"))
    if not isinstance(status, str) or status not in MOVIE_MODE_VALUES:
        return None
    return {"value": status, "ability": list(MOVIE_MODE_VALUES)}


def _validated_card_selection_setting(raw: object) -> dict[str, object] | None:
    if not isinstance(raw, dict):
        return None
    current = raw.get("value")
    ability = raw.get("ability")
    if not isinstance(current, str) or not isinstance(ability, list) or len(ability) < 2:
        return None
    if not all(isinstance(item, str) for item in ability):
        return None
    values = list(ability)
    if len(set(values)) != len(values) or any(item not in CARD_SELECTION_VALUES for item in values):
        return None
    if current not in CARD_SELECTION_VALUES or current not in values:
        return None
    return {"value": current, "ability": values}


def _validated_directory_selection_setting(raw: object) -> dict[str, object] | None:
    if not isinstance(raw, dict):
        return None
    current = raw.get("value")
    ability = raw.get("ability")
    if not isinstance(current, str) or not isinstance(ability, list):
        return None
    if not ability or len(ability) > MAX_STRING_SETTING_OPTIONS:
        return None
    if not all(isinstance(item, str) and DIRECTORY_SELECTION_PATTERN.fullmatch(item) for item in ability):
        return None
    values = list(ability)
    if len(set(values)) != len(values) or current not in values:
        return None
    return {"value": current, "ability": values}


def _validated_file_number_range(raw: object, maximum_allowed: int) -> tuple[int, IntegerRange] | None:
    if not isinstance(raw, dict):
        return None
    current = raw.get("value")
    ability = raw.get("ability")
    if isinstance(current, bool) or not isinstance(current, int) or not isinstance(ability, dict):
        return None
    minimum = ability.get("min")
    maximum = ability.get("max")
    step = ability.get("step")
    if any(isinstance(item, bool) or not isinstance(item, int) for item in (minimum, maximum, step)):
        return None
    assert isinstance(minimum, int) and isinstance(maximum, int) and isinstance(step, int)
    if minimum < 1 or maximum > maximum_allowed or minimum > maximum or step <= 0:
        return None
    if current < minimum or current > maximum or (current - minimum) % step != 0:
        return None
    return current, IntegerRange(minimum=minimum, maximum=maximum, step=step)


def _validated_file_naming_state(
    values: Mapping[FileNamingField, object],
) -> FileNamingState | None:
    if set(values) != set(FILE_NAMING_ENDPOINTS):
        return None
    still_mode = values[FileNamingField.STILL_FILENAME_MODE]
    if not isinstance(still_mode, dict):
        return None
    current_mode = still_mode.get("value")
    raw_options = still_mode.get("ability")
    if not isinstance(current_mode, str) or not isinstance(raw_options, list) or not raw_options:
        return None
    if not all(isinstance(item, str) and item in STILL_FILENAME_MODES for item in raw_options):
        return None
    mode_options = list(raw_options)
    if len(mode_options) > len(STILL_FILENAME_MODES) or len(set(mode_options)) != len(mode_options):
        return None
    if current_mode not in mode_options:
        return None

    text_values: dict[FileNamingField, str] = {}
    for field, pattern in FILE_NAMING_TEXT_PATTERNS.items():
        raw = values[field]
        response_key = FILE_NAMING_ENDPOINTS[field][1]
        text = raw.get(response_key) if isinstance(raw, dict) else None
        if not isinstance(text, str) or pattern.fullmatch(text) is None:
            return None
        text_values[field] = text

    reel = _validated_file_number_range(values[FileNamingField.MOVIE_REEL_NUMBER], 9999)
    clip = _validated_file_number_range(values[FileNamingField.MOVIE_CLIP_NUMBER], 999)
    if reel is None or clip is None:
        return None
    try:
        return FileNamingState(
            still_filename_mode=current_mode,
            still_filename_mode_options=mode_options,
            still_user_setting_1=text_values[FileNamingField.STILL_USER_SETTING_1],
            still_user_setting_2=text_values[FileNamingField.STILL_USER_SETTING_2],
            movie_index=text_values[FileNamingField.MOVIE_INDEX],
            movie_reel_number=reel[0],
            movie_reel_range=reel[1],
            movie_clip_number=clip[0],
            movie_clip_range=clip[1],
            movie_user_defined=text_values[FileNamingField.MOVIE_USER_DEFINED],
        )
    except ValueError:
        return None


def _file_naming_accepts(state: FileNamingState, field: FileNamingField, value: str) -> bool:
    if field is FileNamingField.STILL_FILENAME_MODE:
        return value in state.still_filename_mode_options
    if field in FILE_NAMING_TEXT_PATTERNS:
        return FILE_NAMING_TEXT_PATTERNS[field].fullmatch(value) is not None
    value_range = (
        state.movie_reel_range
        if field is FileNamingField.MOVIE_REEL_NUMBER
        else state.movie_clip_range
    )
    if not value.isascii() or not value.isdigit() or (len(value) > 1 and value.startswith("0")):
        return False
    integer = int(value)
    return (
        value_range.minimum <= integer <= value_range.maximum
        and (integer - value_range.minimum) % value_range.step == 0
    )


def _file_naming_value(state: FileNamingState, field: FileNamingField) -> str:
    return {
        FileNamingField.STILL_FILENAME_MODE: state.still_filename_mode,
        FileNamingField.STILL_USER_SETTING_1: state.still_user_setting_1,
        FileNamingField.STILL_USER_SETTING_2: state.still_user_setting_2,
        FileNamingField.MOVIE_INDEX: state.movie_index,
        FileNamingField.MOVIE_REEL_NUMBER: str(state.movie_reel_number),
        FileNamingField.MOVIE_CLIP_NUMBER: str(state.movie_clip_number),
        FileNamingField.MOVIE_USER_DEFINED: state.movie_user_defined,
    }[field]


def _validated_string_ability_setting(
    raw: object,
    allowed_values: frozenset[str] | None,
) -> dict[str, object] | None:
    if not isinstance(raw, dict):
        return None
    current = raw.get("value")
    ability = raw.get("ability")
    if not isinstance(current, str) or not isinstance(ability, list) or len(ability) < 2:
        return None
    if not all(isinstance(item, str) for item in ability):
        return None
    values = list(ability)
    if len(values) > MAX_STRING_SETTING_OPTIONS or len(set(values)) != len(values):
        return None
    if any(
        not item
        or len(item) > MAX_STRING_SETTING_VALUE_LENGTH
        or (allowed_values is not None and item not in allowed_values)
        for item in values
    ):
        return None
    if current not in values:
        return None
    return {"value": current, "ability": values}


def _structured_setting_parts(key: str) -> tuple[str, str] | None:
    for base_key, fields in (
        (IMAGE_QUALITY_SETTING_KEY, IMAGE_QUALITY_FIELDS),
        (WB_SHIFT_SETTING_KEY, WB_SHIFT_FIELDS),
    ):
        prefix = f"{base_key}."
        if key.startswith(prefix):
            field = key.removeprefix(prefix)
            return (base_key, field) if field in fields else None
    return None


def _first_setting_value(settings: dict[str, object], *keys: str) -> str | None:
    for key in keys:
        value = _setting_value(settings, SETTING_ALIASES.get(key, key))
        if value:
            return value
    return None


def _string_value(value: object) -> str:
    if value is None:
        return ""
    if isinstance(value, bool):
        return "true" if value else "false"
    return str(value)


def _integer_value(value: object | None, key: str) -> int | None:
    if not isinstance(value, dict):
        return None
    try:
        return int(value.get(key, 0))
    except (TypeError, ValueError):
        return None


def _feature_for_setting(key: str) -> CameraFeature:
    if key in {"iso", "shutter", "aperture"}:
        return CameraFeature.EXPOSURE_CONTROL
    if key == "whitebalance":
        return CameraFeature.WHITE_BALANCE_CONTROL
    if key == MOVIE_MODE_SETTING_KEY:
        return CameraFeature.MOVIE_MODE_CONTROL
    if key == ZOOM_SETTING_KEY:
        return CameraFeature.ZOOM_CONTROL
    if key in SOUND_RECORDING_LEVEL_SETTING_KEYS:
        return CameraFeature.SOUND_RECORDING_LEVEL_CONTROL
    if key in SOUND_RECORDING_ENDPOINTS:
        return CameraFeature.SOUND_RECORDING_CONTROL
    if key in FOCUS_BRACKETING_SETTING_KEYS:
        return CameraFeature.FOCUS_BRACKETING_CONTROL
    if key in MOVIE_SETTING_KEYS:
        return CameraFeature.MOVIE_SETTINGS_CONTROL
    if key in CARD_SELECTION_ENDPOINTS:
        return CameraFeature.CARD_SELECTION_CONTROL
    if key == DIRECTORY_SELECTION_SETTING_KEY:
        return CameraFeature.DIRECTORY_CONTROL
    return CameraFeature.ADVANCED_SETTINGS


def _setting_label(key: str) -> str:
    words = re.sub(r"([a-z])([A-Z])", r"\1 \2", key.replace("_", " ").replace("-", " "))
    return " ".join(word.capitalize() for word in words.split()) or key


def _method_supported(value: object) -> bool:
    if value is None or value is False:
        return False
    if isinstance(value, int | float):
        return value != 0
    if isinstance(value, str):
        return bool(value) and value.casefold() not in {"false", "no", "none", "unsupported"}
    return True


def _safe_event_keys(keys: Iterable[str]) -> list[str]:
    result: list[str] = []
    seen: set[str] = set()
    for key in keys:
        safe = str(key).replace("\r", "").replace("\n", "").strip()[:MAX_EVENT_KEY_CHARS]
        if not safe or safe in seen:
            continue
        seen.add(safe)
        result.append(safe)
        if len(result) >= MAX_EVENT_KEYS:
            break
    return result


def _version_number(value: str) -> int:
    return int(value.removeprefix("ver")) if value.removeprefix("ver").isdigit() else 0


def _path_version(path: str) -> int:
    match = re.search(r"/ccapi/ver(\d+)(?:/|$)", path)
    return int(match.group(1)) if match else 0


def _effective_port(value: SplitResult) -> int:
    if value.port is not None:
        return value.port
    return 443 if value.scheme.casefold() == "https" else 80


def _is_media_path(path: str) -> bool:
    name = path.rsplit("/", 1)[-1]
    return "." in name and not name.endswith(".")


def _merge_media_path_groups(groups: list[list[str]]) -> list[str]:
    positions = [0] * len(groups)
    merged: dict[str, None] = {}
    while True:
        advanced = False
        for index, group in enumerate(groups):
            if positions[index] >= len(group):
                continue
            merged.setdefault(group[positions[index]], None)
            positions[index] += 1
            advanced = True
        if not advanced:
            break
    return list(merged)


def _media_kind(path: str) -> str:
    extension = path.rsplit(".", 1)[-1].casefold() if "." in path else ""
    if extension in {"jpg", "jpeg", "hif", "heif", "png"}:
        return "image"
    if extension in {"cr2", "cr3", "raw"}:
        return "raw"
    if extension in {"mp4", "mov"}:
        return "video"
    return "other"


def _supports_ccapi_display_preview(path: str) -> bool:
    clean_path = path.split("?", 1)[0]
    extension = clean_path.rsplit(".", 1)[-1].casefold() if "." in clean_path else ""
    return extension in {"jpg", "jpeg", "cr3"}


def _is_text_content_type(value: str) -> bool:
    normalized = value.casefold()
    return normalized.startswith("text/") or "json" in normalized or "html" in normalized


def _image_content_type(value: bytes) -> str | None:
    if value.startswith(b"\xff\xd8\xff"):
        return "image/jpeg"
    if value.startswith(b"\x89PNG\r\n\x1a\n"):
        return "image/png"
    if value.startswith((b"GIF87a", b"GIF89a")):
        return "image/gif"
    if len(value) >= 12 and value.startswith(b"RIFF") and value[8:12] == b"WEBP":
        return "image/webp"
    return None


def _looks_like_text_payload(value: bytes) -> bool:
    first = value.lstrip()[:1]
    return first in {b"{", b"[", b"<"}
