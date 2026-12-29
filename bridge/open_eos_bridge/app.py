from __future__ import annotations

import asyncio
import errno
import hashlib
import hmac
import os
import shutil
import tempfile
import threading
import time
from collections.abc import Callable
from concurrent.futures import ThreadPoolExecutor
from contextlib import asynccontextmanager, nullcontext, suppress
from pathlib import Path
from typing import Literal
from urllib.parse import quote

from fastapi import APIRouter, Depends, FastAPI, Header, Query, Request, Response
from fastapi.exceptions import RequestValidationError
from fastapi.responses import FileResponse, JSONResponse, StreamingResponse
from fastapi.staticfiles import StaticFiles
from starlette.background import BackgroundTask

from . import __version__
from .ccapi import CcapiEngine, CcapiSession
from .edsdk import EdsdkEngine
from .engine import CameraEngine, NetworkCameraEngine
from .engine_registry import LocalEngineRegistry
from .errors import BridgeError, unsupported
from .gphoto2 import GPhoto2Engine, GPhoto2Session
from .jpeg_original import MAX_ENCODED_BYTES, validate_jpeg_original
from .media_cancellation import MediaCancellation
from .media_listing import MediaListingStreams, accepts_media_stream
from .media_metadata import media_response_content_type
from .media_streaming import (
    InvalidMediaRange,
    MediaPlaybackCache,
    MediaPlaybackCacheFull,
    MediaPlaybackTickets,
    has_playback_storage_capacity,
    parse_media_range,
)
from .media_upload import validate_upload_request
from .models import (
    BulbOwnerRequest,
    BulbOwnerResult,
    CameraCapabilities,
    CameraEvent,
    CameraFeature,
    CameraFocusInfo,
    CameraInfo,
    CameraList,
    CameraStatus,
    DirectoryCreateRequest,
    DirectoryCreateResult,
    EngineHealth,
    ErrorDetail,
    ErrorResponse,
    FileNamingField,
    FileNamingState,
    FileNamingUpdate,
    FocusDriveRequest,
    FocusResult,
    HealthResponse,
    HeldAutofocusRequest,
    HeldAutofocusState,
    LiveViewMagnificationRequest,
    LiveViewMagnificationResult,
    LiveViewStartRequest,
    LiveViewState,
    MaintenanceLiveViewStartRequest,
    MaintenanceLiveViewState,
    MaintenanceLiveViewStopRequest,
    MaintenanceRequest,
    MediaArchiveUpdate,
    MediaItem,
    MediaList,
    MediaPlaybackTicket,
    MediaProtectionUpdate,
    MediaRatingUpdate,
    MediaRotationUpdate,
    SensorCleaningRequest,
    SessionCreated,
    SessionCreateRequest,
    SettingUpdate,
    StillCaptureRequest,
    TapFocusRequest,
)
from .rtp import MAX_DECODED_AUDIO_AGE_SECONDS
from .sessions import SessionManager

MEDIA_CANCEL_EXECUTOR = ThreadPoolExecutor(max_workers=4, thread_name_prefix="media-cancel")

LOOPBACK_CLIENTS = {"127.0.0.1", "::1", "testclient"}
STATIC_DIRECTORY = Path(__file__).with_name("static")
UI_HEADERS = {
    "Cache-Control": "no-cache",
    "Content-Security-Policy": (
        "default-src 'self'; img-src 'self' blob:; connect-src 'self'; "
        "style-src 'self'; script-src 'self'; object-src 'none'; base-uri 'none'; frame-ancestors 'none'"
    ),
    "Referrer-Policy": "no-referrer",
    "X-Content-Type-Options": "nosniff",
    "X-Frame-Options": "DENY",
}


def _remove_staged_media(path: Path) -> None:
    with suppress(FileNotFoundError, OSError):
        path.unlink()


def _stage_media(
    item: MediaItem,
    chunks,
    *,
    playback: bool = False,
    max_bytes: int | None = None,
    jpeg_validation: bool = False,
    cancellation: MediaCancellation | None = None,
    on_activity: Callable[[], bool] | None = None,
) -> tuple[MediaItem, Path]:
    """Read a camera response completely so HTTP length errors happen before headers."""
    iterator = iter(chunks)
    descriptor: int | None = None
    staged: Path | None = None
    expected = item.size_bytes
    actual = 0
    digest = hashlib.sha256() if jpeg_validation else None
    completed = False
    next_activity_at = 0.0
    try:
        descriptor, name = tempfile.mkstemp(prefix="open-eos-media-", suffix=".bin")
        staged = Path(name)
        if playback and not has_playback_storage_capacity(expected, shutil.disk_usage(staged.parent).free):
            raise BridgeError(
                "MEDIA_PLAYBACK_STORAGE_UNAVAILABLE",
                f"There is not enough free space to prepare camera media '{item.name}' for playback.",
                status_code=507,
                feature=CameraFeature.MEDIA_DOWNLOAD.value,
            )
        if max_bytes is not None and expected > max_bytes:
            raise BridgeError("MEDIA_ORIGINAL_JPEG_INVALID", "Original JPEG exceeds the encoded-size limit.",
                              status_code=502, feature=CameraFeature.MEDIA_DOWNLOAD.value)
        destination = os.fdopen(descriptor, "wb")
        descriptor = None  # The file object now owns the descriptor.
        with destination:
            for chunk in iterator:
                if cancellation is not None:
                    cancellation.check()
                if not chunk:
                    continue
                if (
                    on_activity is not None
                    and time.monotonic() >= next_activity_at
                    and not on_activity()
                ):
                    raise BridgeError(
                        "MEDIA_PLAYBACK_EXPIRED",
                        "The camera video playback ticket expired while preparing the file.",
                        status_code=404,
                        feature=CameraFeature.MEDIA_DOWNLOAD.value,
                    )
                if on_activity is not None and time.monotonic() >= next_activity_at:
                    next_activity_at = time.monotonic() + 30
                actual += len(chunk)
                if max_bytes is not None and actual > max_bytes:
                    raise BridgeError("MEDIA_ORIGINAL_JPEG_INVALID", "Original JPEG exceeds the encoded-size limit.",
                                      status_code=502, feature=CameraFeature.MEDIA_DOWNLOAD.value)
                if expected > 0 and actual > expected:
                    raise BridgeError(
                        "MEDIA_LENGTH_MISMATCH",
                        f"Camera media '{item.name}' exceeded its declared size ({expected} bytes).",
                        status_code=502,
                        feature=CameraFeature.MEDIA_DOWNLOAD.value,
                    )
                destination.write(chunk)
                if digest is not None:
                    digest.update(chunk)
            # Empty JPEGs without a positive declared length retain the decoder's error contract.
            if (actual == 0 and not jpeg_validation) or (expected > 0 and actual != expected):
                raise BridgeError(
                    "MEDIA_LENGTH_MISMATCH",
                    f"Camera media '{item.name}' was truncated ({actual} of {expected} bytes).",
                    status_code=502,
                    feature=CameraFeature.MEDIA_DOWNLOAD.value,
                )
        if cancellation is not None:
            cancellation.check()
        if digest is not None:
            validate_jpeg_original(staged, expected_sha256=digest.hexdigest())
        result = item.model_copy(update={"size_bytes": actual}), staged
        completed = True
        return result
    except OSError as error:
        if staged is not None:
            _remove_staged_media(staged)
        if playback and error.errno == errno.ENOSPC:
            raise BridgeError(
                "MEDIA_PLAYBACK_STORAGE_UNAVAILABLE",
                f"There is not enough free space to prepare camera media '{item.name}' for playback.",
                status_code=507,
                feature=CameraFeature.MEDIA_DOWNLOAD.value,
            ) from error
        raise
    except BaseException:
        if staged is not None:
            _remove_staged_media(staged)
        raise
    finally:
        if descriptor is not None:
            with suppress(OSError):
                os.close(descriptor)
        if not completed and staged is not None:
            _remove_staged_media(staged)
        try:
            close = getattr(iterator, "close", None)
            if callable(close):
                close()
        except BaseException:
            # A close failure cannot orphan a completed path or mask a primary failure.
            if staged is not None:
                _remove_staged_media(staged)
            if completed:
                raise


def _staged_media_chunks(
    path: Path,
    byte_range,
    on_activity: Callable[[], bool] | None = None,
    on_close: Callable[[], None] | None = None,
):
    try:
        with path.open("rb") as source:
            if byte_range is not None:
                source.seek(byte_range.start)
                remaining = byte_range.length
            else:
                remaining = None
            next_activity_at = 0.0
            while True:
                if (
                    on_activity is not None
                    and time.monotonic() >= next_activity_at
                    and not on_activity()
                ):
                    return
                if on_activity is not None and time.monotonic() >= next_activity_at:
                    next_activity_at = time.monotonic() + 30
                chunk = source.read(1024 * 1024 if remaining is None else min(1024 * 1024, remaining))
                if not chunk:
                    return
                yield chunk
                if remaining is not None:
                    remaining -= len(chunk)
                    if remaining <= 0:
                        return
    finally:
        if on_close is not None:
            on_close()


async def _run_media_preparation(request: Request, prepare: Callable[[MediaCancellation], Response]) -> Response:
    cancellation = MediaCancellation()
    task = asyncio.create_task(asyncio.to_thread(prepare, cancellation))

    async def cancel_and_drain_signal() -> None:
        # A failed close must not abandon the preparation worker or replace the
        # original task cancellation. The owner remains cancelled; gphoto2 also
        # fences the runner when child cleanup cannot be confirmed.
        with suppress(Exception):
            await asyncio.get_running_loop().run_in_executor(MEDIA_CANCEL_EXECUTOR, cancellation.cancel)

    try:
        while not task.done():
            if await request.is_disconnected():
                await cancel_and_drain_signal()
            await asyncio.wait({task}, timeout=0.05)
        response = await task
        try:
            cancellation.check()
        except BridgeError:
            if response.background is not None:
                await response.background()
            raise
        return response
    except asyncio.CancelledError:
        await cancel_and_drain_signal()
        with suppress(Exception, asyncio.CancelledError):
            response = await asyncio.shield(task)
            if response.background is not None:
                await response.background()
        raise


async def _run_media_upload(
    request: Request,
    upload: Callable[[str, Path, int, str, threading.Event | None], MediaItem],
    filename: str,
    source: Path,
    size_bytes: int,
    content_type: str,
) -> MediaItem:
    cancelled = threading.Event()
    task = asyncio.create_task(
        asyncio.to_thread(upload, filename, source, size_bytes, content_type, cancelled)
    )
    try:
        while not task.done():
            if await request.is_disconnected():
                cancelled.set()
            await asyncio.wait({task}, timeout=0.05)
        return await task
    except asyncio.CancelledError:
        cancelled.set()
        with suppress(Exception, asyncio.CancelledError):
            await asyncio.shield(task)
        raise
    finally:
        cancelled.set()


def create_app(
    *,
    engine: CameraEngine | None = None,
    edsdk_engine: CameraEngine | None = None,
    ccapi_engine: NetworkCameraEngine | None = None,
    token: str | None = None,
) -> FastAPI:
    camera_engine = engine or GPhoto2Engine()
    optional_edsdk_engine = edsdk_engine or EdsdkEngine()
    local_engine_list = [camera_engine]
    if optional_edsdk_engine.name != camera_engine.name:
        local_engine_list.append(optional_edsdk_engine)
    local_engines = LocalEngineRegistry(local_engine_list, default_engine=camera_engine.name)
    network_engine = ccapi_engine or CcapiEngine()
    configured_token = token if token is not None else os.environ.get("OPEN_EOS_BRIDGE_TOKEN")
    manager = SessionManager(local_engines, network_engine)
    playback_tickets = MediaPlaybackTickets()
    playback_cache = MediaPlaybackCache(max_entries=4)
    media_listings = MediaListingStreams()

    @asynccontextmanager
    async def lifespan(_: FastAPI):
        yield
        media_listings.close()
        playback_cache.clear()
        manager.close_all()

    application = FastAPI(
        title="Open EOS Control Desktop Bridge",
        version=__version__,
        lifespan=lifespan,
    )
    application.state.session_manager = manager
    application.state.media_listings = media_listings

    @application.get("/", include_in_schema=False, response_class=FileResponse)
    def desktop_control() -> FileResponse:
        return FileResponse(STATIC_DIRECTORY / "index.html", headers=UI_HEADERS)

    @application.get("/favicon.ico", include_in_schema=False, response_class=FileResponse)
    def favicon() -> FileResponse:
        return FileResponse(
            STATIC_DIRECTORY / "app-icon.png",
            media_type="image/png",
            headers={"Cache-Control": "public, max-age=86400"},
        )

    def renew_playback(ticket: str) -> bool:
        grant = playback_tickets.resolve(ticket, renew=True)
        if grant is None:
            return False
        playback_cache.renew(ticket, grant.expires_at)
        return True

    def media_response(
        session_id: str,
        media_id: str,
        request: Request,
        *,
        inline: bool,
        playback_token: str | None = None,
        single_attempt: bool = False,
        jpeg_validation: bool = False,
        cancellation: MediaCancellation | None = None,
    ) -> Response:
        if cancellation is not None:
            cancellation.check()
        session = manager.get(session_id)
        if jpeg_validation and not single_attempt:
            raise BridgeError("INVALID_ORIGINAL_VALIDATION", "JPEG validation requires a single original GET.",
                              status_code=422)
        if single_attempt:
            if not isinstance(session, CcapiSession):
                raise unsupported("MEDIA_SINGLE_ORIGINAL", session.engine_name)
            if request.method != "GET":
                raise BridgeError(
                    "INVALID_ORIGINAL_ATTEMPT",
                    "Single original evidence requires a GET transfer.",
                    status_code=422,
                )
        range_header = request.headers.get("range")
        if single_attempt and range_header is not None:
            raise BridgeError(
                "INVALID_ORIGINAL_ATTEMPT",
                "Single original evidence requires a complete response without Range.",
                status_code=422,
            )
        cached = playback_cache.get(playback_token) if playback_token else None
        cache_owned = cached is not None
        if cached is not None:
            item = cached.item
            staged = cached.path
        elif request.method == "HEAD":
            item = session.media_info(media_id)
            staged = None
        else:
            item, chunks = (
                session.download_media(media_id, single_attempt=single_attempt,
                                       jpeg_validation=jpeg_validation, cancellation=cancellation)
                if isinstance(session, CcapiSession)
                else session.download_media(media_id, cancellation=cancellation)
                if isinstance(session, GPhoto2Session) else session.download_media(media_id)
            )
            item, staged = _stage_media(
                item,
                chunks,
                playback=playback_token is not None,
                max_bytes=MAX_ENCODED_BYTES if jpeg_validation else None,
                jpeg_validation=jpeg_validation,
                cancellation=cancellation,
                on_activity=(
                    lambda: renew_playback(playback_token)
                    if playback_token
                    else True
                ),
            )
            if jpeg_validation:
                item = item.model_copy(update={"content_type": "image/jpeg"})
            if playback_token:
                try:
                    grant = playback_tickets.resolve(playback_token, renew=True)
                    if grant is not None:
                        playback_cache.put(playback_token, session_id, item, staged, grant.expires_at)
                        # Revocation can finish between the initial grant check and cache publication.
                        grant = playback_tickets.resolve(playback_token)
                    if grant is None:
                        raise BridgeError(
                            "MEDIA_PLAYBACK_EXPIRED",
                            "The camera video playback ticket expired while preparing the file.",
                            status_code=404,
                            feature=CameraFeature.MEDIA_DOWNLOAD.value,
                        )
                    cache_owned = True
                except MediaPlaybackCacheFull as error:
                    raise BridgeError(
                        "MEDIA_PLAYBACK_BUSY",
                        "Too many camera videos are already prepared for playback.",
                        status_code=503,
                        feature=CameraFeature.MEDIA_DOWNLOAD.value,
                    ) from error
                finally:
                    if not cache_owned:
                        playback_cache.remove(playback_token)
                        _remove_staged_media(staged)
        size_bytes = item.size_bytes
        try:
            byte_range = parse_media_range(range_header, size_bytes)
        except InvalidMediaRange:
            if staged is not None and not cache_owned:
                _remove_staged_media(staged)
            return Response(
                status_code=416,
                headers={"Content-Range": f"bytes */{size_bytes}", "Cache-Control": "no-store"},
            )
        headers = {
            "Accept-Ranges": "bytes",
            "Cache-Control": "private, no-store, max-age=0",
            "Content-Disposition": f"{'inline' if inline else 'attachment'}; filename*=UTF-8''{quote(item.name)}",
        }
        if single_attempt:
            headers["X-Open-EOS-Original-Attempt"] = "single-v1"
        if jpeg_validation:
            headers["X-Open-EOS-Original-Validation"] = "jpeg-v1"
        if byte_range is not None:
            headers["X-Open-EOS-Range-Mode"] = "staged-file"
        status_code = 200
        if byte_range is not None:
            status_code = 206
            headers["Content-Range"] = f"bytes {byte_range.start}-{byte_range.end}/{size_bytes}"
            headers["Content-Length"] = str(byte_range.length)
        elif size_bytes > 0:
            headers["Content-Length"] = str(size_bytes)
        if request.method == "HEAD":
            return Response(
                status_code=status_code, media_type=media_response_content_type(item.content_type), headers=headers,
            )
        return StreamingResponse(
            _staged_media_chunks(
                staged,
                byte_range,
                on_activity=(
                    lambda: renew_playback(playback_token)
                    if playback_token
                    else True
                ),
                on_close=(
                    lambda: playback_cache.cleanup_orphan(playback_token, staged)
                    if playback_token
                    else None
                ),
            ),
            status_code=status_code,
            media_type=media_response_content_type(item.content_type),
            headers=headers,
            background=None if cache_owned else BackgroundTask(_remove_staged_media, staged),
        )

    @application.api_route("/v1/media-playback/{ticket}", methods=["GET", "HEAD"], include_in_schema=False)
    async def play_media(ticket: str, request: Request) -> Response:
        grant = playback_tickets.resolve(ticket, renew=True)
        if grant is None:
            playback_cache.remove(ticket)
            return Response(status_code=404, headers={"Cache-Control": "no-store"})
        playback_cache.renew(ticket, grant.expires_at)
        try:
            if request.method == "HEAD":
                return await _run_media_preparation(request, lambda cancellation: media_response(
                    grant.session_id, grant.media_id, request, inline=True,
                    playback_token=ticket, cancellation=cancellation))
            def prepare_playback(cancellation: MediaCancellation) -> Response:
                # The cache lock is synchronous. Never hold/wait for it on the event loop.
                with playback_cache.preparing(ticket):
                    cancellation.check()
                    active_grant = playback_tickets.resolve(ticket, renew=True)
                    if active_grant is None:
                        playback_cache.remove(ticket)
                        return Response(status_code=404, headers={"Cache-Control": "no-store"})
                    playback_cache.renew(ticket, active_grant.expires_at)
                    return media_response(
                        active_grant.session_id, active_grant.media_id, request, inline=True,
                        playback_token=ticket, cancellation=cancellation)

            return await _run_media_preparation(request, prepare_playback)
        except (BridgeError, asyncio.CancelledError):
            playback_tickets.revoke(ticket)
            playback_cache.remove(ticket)
            raise

    @application.delete("/v1/media-playback/{ticket}", status_code=204, include_in_schema=False)
    def revoke_media_playback(ticket: str) -> Response:
        playback_tickets.revoke(ticket)
        playback_cache.remove(ticket)
        return Response(status_code=204, headers={"Cache-Control": "no-store"})

    @application.exception_handler(BridgeError)
    async def bridge_error_handler(_: Request, error: BridgeError) -> JSONResponse:
        payload = ErrorResponse(
            error=ErrorDetail(
                code=error.code,
                message=error.message,
                feature=error.feature,
                engine=error.engine,
                connection_reason=(
                    error.connection_reason
                    if error.code == "CCAPI_DISCOVERY_FAILED" and error.status_code == 502 and error.engine == "ccapi"
                    else None
                ),
                capture_config_receipt=(
                    error.capture_config_receipt
                    if error.code == "CAPTURE_CONFIG_READBACK_FAILED"
                    and error.status_code == 502 and error.engine == "ccapi"
                    and error.feature in {"DIRECTORY_CONTROL", "FILE_NAMING_CONTROL"}
                    else None
                ),
            )
        )
        return JSONResponse(
            status_code=error.status_code,
            content=payload.model_dump(mode="json", by_alias=True, exclude_none=True),
            headers={"WWW-Authenticate": "Bearer"} if error.status_code == 401 else None,
        )

    @application.exception_handler(RequestValidationError)
    async def validation_error_handler(_: Request, error: RequestValidationError) -> JSONResponse:
        details = []
        for issue in error.errors()[:10]:
            location = ".".join(str(part) for part in issue.get("loc", ()))
            details.append(f"{location}: {issue.get('msg', 'invalid value')}")
        payload = ErrorResponse(
            error=ErrorDetail(
                code="INVALID_REQUEST",
                message="; ".join(details)[:2000] or "The request is invalid.",
            )
        )
        return JSONResponse(
            status_code=422,
            content=payload.model_dump(mode="json", by_alias=True, exclude_none=True),
        )

    def authorize(request: Request, authorization: str | None = Header(default=None)) -> None:
        client_host = request.client.host if request.client else ""
        if configured_token:
            scheme, _, credential = (authorization or "").partition(" ")
            if scheme.casefold() != "bearer" or not hmac.compare_digest(credential, configured_token):
                raise BridgeError(
                    "AUTHENTICATION_REQUIRED",
                    "Provide the configured desktop bridge Bearer token.",
                    status_code=401,
                )
            return
        if client_host not in LOOPBACK_CLIENTS:
            raise BridgeError(
                "LOOPBACK_ONLY",
                "Set OPEN_EOS_BRIDGE_TOKEN before accepting non-loopback clients.",
                status_code=403,
            )

    @application.get("/health", response_model=HealthResponse)
    def health() -> HealthResponse:
        network_available, network_version, network_detail = network_engine.health()
        engines = local_engines.health()
        engines[network_engine.name] = EngineHealth(
            available=network_available,
            version=network_version,
            detail=network_detail,
        )
        return HealthResponse(
            version=__version__,
            auth_required=bool(configured_token),
            loopback_only=not bool(configured_token),
            engines=engines,
        )

    router = APIRouter(prefix="/v1", dependencies=[Depends(authorize)])

    @router.get("/cameras", response_model=CameraList)
    def cameras() -> CameraList:
        return CameraList(cameras=manager.discover())

    @router.post("/session", response_model=SessionCreated, status_code=201)
    def create_session(payload: SessionCreateRequest) -> SessionCreated:
        return manager.create(payload)

    @router.get("/session/{session_id}/info", response_model=CameraInfo)
    def camera_info(session_id: str) -> CameraInfo:
        return manager.get(session_id).info()

    @router.get("/session/{session_id}/status", response_model=CameraStatus)
    def camera_status(session_id: str) -> CameraStatus:
        return manager.get(session_id).status()

    @router.get("/session/{session_id}/capabilities", response_model=CameraCapabilities)
    def camera_capabilities(session_id: str) -> CameraCapabilities:
        return manager.get(session_id).capabilities()

    @router.get("/session/{session_id}/events", response_model=CameraEvent)
    def camera_events(session_id: str) -> CameraEvent:
        return manager.get(session_id).poll_event()

    @router.delete("/session/{session_id}/events", status_code=204)
    def stop_camera_events(session_id: str) -> Response:
        manager.get(session_id).stop_event_polling()
        return Response(status_code=204)

    @router.get("/session/{session_id}/settings/{key}")
    def read_camera_setting(session_id: str, key: str, response: Response) -> dict[str, object]:
        response.headers["Cache-Control"] = "no-store"
        reader = getattr(manager.get(session_id), "read_setting", None)
        if not callable(reader):
            raise BridgeError("UNSUPPORTED_SETTING_READBACK", "Fresh scoped setting readback is unavailable.",
                              status_code=409)
        return reader(key)

    @router.post("/session/{session_id}/settings/{key}/outcome")
    def apply_camera_setting_outcome(session_id: str, key: str, payload: SettingUpdate,
                                     response: Response) -> dict[str, object]:
        with manager.camera_mutation(session_id) as session:
            response.headers["Cache-Control"] = "no-store"
            writer = getattr(session, "apply_setting_outcome", None)
            if not callable(writer):
                raise BridgeError("UNSUPPORTED_SETTING_OUTCOME",
                                  "Scoped setting writes are unavailable for this provider.",
                                  status_code=409)
            return writer(key, payload.value)

    @router.post("/session/{session_id}/settings/{key}", response_model=CameraStatus)
    def set_camera_setting(session_id: str, key: str, payload: SettingUpdate) -> CameraStatus:
        with manager.camera_mutation(session_id) as session:
            return session.set_setting(key, payload.value)

    @router.post("/session/{session_id}/directories", response_model=DirectoryCreateResult)
    def create_camera_directory(session_id: str, payload: DirectoryCreateRequest) -> DirectoryCreateResult:
        with manager.camera_mutation(session_id) as session:
            return DirectoryCreateResult(name=session.create_directory(payload.name))

    @router.get("/session/{session_id}/capture-configuration/{operation}")
    def read_capture_configuration(session_id: str, operation: str, response: Response) -> dict[str, object]:
        response.headers["Cache-Control"] = "no-store"
        session = manager.get(session_id)
        reader = getattr(session, "read_capture_configuration", None)
        if operation not in {"create-directory", "set-file-naming"} or not callable(reader):
            raise BridgeError("UNSUPPORTED_CAPTURE_CONFIGURATION_READBACK",
                              "Fresh capture-configuration readback is unavailable.", status_code=409)
        return reader(operation)

    @router.put(
        "/session/{session_id}/file-naming/{field}",
        response_model=FileNamingState,
    )
    def set_camera_file_naming(
        session_id: str,
        field: FileNamingField,
        payload: FileNamingUpdate,
    ) -> FileNamingState:
        with manager.camera_mutation(session_id) as session:
            return session.set_file_naming(field, payload.value)

    @router.post("/session/{session_id}/maintenance/{operation}/outcome")
    def perform_maintenance_outcome(session_id: str, operation: str, payload: MaintenanceRequest,
                                    response: Response) -> dict[str, object]:
        with manager.camera_mutation(session_id) as session:
            response.headers["Cache-Control"] = "no-store"
            performer = getattr(session, "perform_maintenance_outcome", None)
            if not callable(performer):
                raise BridgeError("UNSUPPORTED_MAINTENANCE_OUTCOME", "Scoped maintenance is unavailable.",
                                  status_code=409)
            return performer(operation, payload.auto_power_off)

    @router.get("/session/{session_id}/maintenance/{operation}")
    def read_maintenance(session_id: str, operation: str, response: Response) -> dict[str, object]:
        response.headers["Cache-Control"] = "no-store"
        session = manager.get(session_id)
        reader = getattr(session, "read_maintenance", None)
        if not callable(reader):
            raise BridgeError("UNSUPPORTED_MAINTENANCE_READBACK", "Read-only maintenance observation unavailable.",
                              status_code=409)
        return reader(operation)

    @router.delete("/session/{session_id}/maintenance/control/session", status_code=204)
    def retire_maintenance_session(session_id: str) -> Response:
        manager.retire_maintenance(session_id)
        return Response(status_code=204, headers={"Cache-Control": "no-store"})

    @router.delete("/session/{session_id}/maintenance/control/events", status_code=204)
    def stop_maintenance_events(session_id: str) -> Response:
        session = manager.get(session_id)
        operation = getattr(session, "maintenance_stop_events", None)
        if not callable(operation):
            raise unsupported("MAINTENANCE_CONTROLS", session.engine_name)
        operation()
        return Response(status_code=204, headers={"Cache-Control": "no-store"})

    @router.post("/session/{session_id}/maintenance/control/liveview/stop", response_model=MaintenanceLiveViewState,
                 response_model_exclude_none=True)
    def stop_maintenance_live_view(session_id: str, response: Response,
                                   payload: MaintenanceLiveViewStopRequest | None = None) -> MaintenanceLiveViewState:
        response.headers["Cache-Control"] = "no-store"
        payload = payload or MaintenanceLiveViewStopRequest()
        return manager.maintenance_live_view(session_id).stop(
            prepare_restore=payload.prepare_restore, restore_token=payload.restore_token)

    @router.post("/session/{session_id}/maintenance/control/liveview/start", response_model=MaintenanceLiveViewState,
                 response_model_exclude_none=True)
    def start_maintenance_live_view(
        session_id: str, payload: MaintenanceLiveViewStartRequest, response: Response,
    ) -> MaintenanceLiveViewState:
        response.headers["Cache-Control"] = "no-store"
        request = LiveViewStartRequest(fps=payload.fps, source=payload.source, size=payload.size)
        return manager.maintenance_live_view(session_id).start(request, payload.restore_token)

    @router.post("/session/{session_id}/clock/sync", response_model=CameraStatus)
    def sync_camera_clock(session_id: str) -> CameraStatus:
        with manager.camera_mutation(session_id) as session:
            return session.sync_camera_clock()

    @router.post("/session/{session_id}/maintenance/sensor-cleaning", status_code=204)
    def clean_sensor(session_id: str, payload: SensorCleaningRequest) -> Response:
        with manager.camera_mutation(session_id) as session:
            session.clean_sensor(payload.auto_power_off)
            return Response(status_code=204)

    @router.post("/session/{session_id}/power/sleep", status_code=204)
    def sleep_camera(session_id: str) -> Response:
        with manager.camera_mutation(session_id) as session:
            session.sleep_camera()
            return Response(status_code=204)

    @router.post("/session/{session_id}/capture/still", response_model=CameraStatus)
    def capture_still(session_id: str, payload: StillCaptureRequest | None = None) -> CameraStatus:
        with manager.camera_mutation(session_id) as session:
            if payload is None or payload.af:
                # Preserve the existing provider call contract, including external EDSDK providers.
                return session.capture_still()
            if not isinstance(session, CcapiSession):
                raise unsupported(
                    CameraFeature.STILL_CAPTURE.value, session.engine_name,
                    "This engine does not support a shutter request without autofocus.",
                )
            return session.capture_still(autofocus=False)

    @router.post("/session/{session_id}/bulb/start", response_model=CameraStatus)
    def start_bulb_exposure(session_id: str) -> CameraStatus:
        return manager.start_bulb_exposure(session_id)

    @router.post("/session/{session_id}/bulb/stop", response_model=CameraStatus)
    def stop_bulb_exposure(session_id: str) -> CameraStatus:
        return manager.stop_bulb_exposure(session_id)

    @router.post("/session/{session_id}/bulb/start/owned", response_model=BulbOwnerResult,
                 response_model_exclude_none=True)
    def start_owned_bulb(session_id: str, payload: BulbOwnerRequest, response: Response) -> BulbOwnerResult:
        response.headers["Cache-Control"] = "no-store"
        return manager.start_bulb_exposure(session_id, payload.owner_id)

    @router.post("/session/{session_id}/bulb/stop/owned", response_model=BulbOwnerResult,
                 response_model_exclude_none=True)
    def stop_owned_bulb(session_id: str, payload: BulbOwnerRequest, response: Response) -> BulbOwnerResult:
        response.headers["Cache-Control"] = "no-store"
        return manager.stop_bulb_exposure(session_id, payload.owner_id)

    @router.post("/session/{session_id}/shutter/half-press", response_model=CameraStatus)
    def half_press_shutter(session_id: str) -> CameraStatus:
        with manager.camera_mutation(session_id) as session:
            return session.half_press_shutter()

    @router.post("/session/{session_id}/focus/auto", response_model=CameraStatus)
    def autofocus(session_id: str) -> CameraStatus:
        with manager.camera_mutation(session_id) as session:
            return session.autofocus()

    @router.post("/session/{session_id}/focus/auto/start", response_model=HeldAutofocusState)
    def start_autofocus(session_id: str, payload: HeldAutofocusRequest) -> HeldAutofocusState:
        with manager.camera_mutation(session_id) as session:
            if not isinstance(session, CcapiSession):
                raise unsupported(CameraFeature.AUTOFOCUS.value, session.engine_name,
                                  "This engine does not support held autofocus.")
            return session.start_autofocus(payload.owner_id)

    @router.post("/session/{session_id}/focus/auto/stop", response_model=HeldAutofocusState)
    def stop_autofocus(session_id: str, payload: HeldAutofocusRequest) -> HeldAutofocusState:
        session = manager.get(session_id)
        if not isinstance(session, CcapiSession):
            raise unsupported(CameraFeature.AUTOFOCUS.value, session.engine_name,
                              "This engine does not support held autofocus.")
        return session.stop_autofocus(payload.owner_id)

    @router.get("/session/{session_id}/recording/observation")
    def read_recording_observation(session_id: str, response: Response) -> dict[str, object]:
        response.headers["Cache-Control"] = "no-store"
        session = manager.get(session_id)
        reader = getattr(session, "read_recording_observation", None)
        if not callable(reader):
            raise unsupported("RECORDING_OBSERVATION", session.engine_name)
        return reader()

    @router.post("/session/{session_id}/recording/{operation}/outcome")
    def perform_recording_outcome(session_id: str, operation: str, response: Response) -> dict[str, object]:
        admission = nullcontext(manager.get(session_id)) if operation == "stop" else manager.camera_mutation(session_id)
        with admission as session:
            response.headers["Cache-Control"] = "no-store"
            performer = getattr(session, "perform_recording_outcome", None)
            if not callable(performer):
                raise unsupported("RECORDING_OUTCOME", session.engine_name)
            return performer(operation)

    @router.post("/session/{session_id}/recording/start", response_model=CameraStatus)
    def start_recording(session_id: str) -> CameraStatus:
        with manager.camera_mutation(session_id) as session:
            return session.start_recording()

    @router.post("/session/{session_id}/recording/stop", response_model=CameraStatus)
    def stop_recording(session_id: str) -> CameraStatus:
        return manager.get(session_id).stop_recording()

    @router.post("/session/{session_id}/focus/tap", response_model=FocusResult, response_model_exclude_none=True)
    def tap_focus(session_id: str, payload: TapFocusRequest) -> FocusResult:
        with manager.camera_mutation(session_id) as session:
            return session.tap_focus(payload.x, payload.y)

    @router.post("/session/{session_id}/whitebalance/click", response_model=CameraStatus)
    def click_white_balance(session_id: str, payload: TapFocusRequest) -> CameraStatus:
        with manager.camera_mutation(session_id) as session:
            return session.click_white_balance(payload.x, payload.y)

    @router.post("/session/{session_id}/focus/drive", response_model=FocusResult, response_model_exclude_none=True)
    def drive_focus(session_id: str, payload: FocusDriveRequest) -> FocusResult:
        with manager.camera_mutation(session_id) as session:
            return session.drive_focus(payload.direction, payload.step)

    @router.post(
        "/session/{session_id}/liveview/start",
        response_model=LiveViewState,
        response_model_exclude_none=True,
    )
    def start_live_view(session_id: str, payload: LiveViewStartRequest) -> LiveViewState:
        with manager.camera_mutation(session_id) as session:
            session.start_live_view(payload)
            requested_fps = getattr(session, "requested_fps", min(payload.fps, 5))
            source = getattr(session, "live_view_source", payload.source)
            size = getattr(session, "live_view_size", None)
            return LiveViewState(active=True, requested_fps=requested_fps, source=source, size=size)

    @router.post("/session/{session_id}/liveview/stop", response_model=LiveViewState)
    def stop_live_view(session_id: str) -> LiveViewState:
        return manager.maintenance_live_view(session_id).stop_ordinary()

    @router.post(
        "/session/{session_id}/liveview/magnification",
        response_model=LiveViewMagnificationResult,
    )
    def set_live_view_magnification(
        session_id: str,
        payload: LiveViewMagnificationRequest,
    ) -> LiveViewMagnificationResult:
        with manager.camera_mutation(session_id) as session:
            return session.set_live_view_magnification(payload.value)

    @router.get("/session/{session_id}/liveview/frame")
    def live_view_frame(session_id: str) -> Response:
        frame = manager.get(session_id).live_view_frame()
        return Response(
            content=frame,
            media_type="image/jpeg",
            headers={"Cache-Control": "no-store, max-age=0"},
        )

    @router.get("/session/{session_id}/liveview/focus-info", response_model=CameraFocusInfo | None)
    def live_view_focus_info(session_id: str, response: Response) -> CameraFocusInfo | None:
        session = manager.get(session_id)
        response.headers["Cache-Control"] = "no-store, max-age=0"
        if not isinstance(session, CcapiSession):
            raise unsupported("FOCUS_INFO", session.engine_name)
        return session.live_view_focus_info()

    @router.get("/session/{session_id}/liveview/audio")
    def live_view_audio(
        session_id: str,
        after: int = Query(default=0, ge=0),
        timeout_ms: int = Query(default=1_000, alias="timeoutMs", ge=0, le=5_000),
    ) -> Response:
        session = manager.get(session_id)
        reader = getattr(session, "live_view_audio", None)
        if not callable(reader):
            raise unsupported(
                "LIVE_VIEW_RTP_AUDIO",
                getattr(session, "engine_name", "unknown"),
                "The active camera engine does not provide RTP audio.",
            )
        chunk = reader(after_generation=after, timeout=timeout_ms / 1_000)
        if chunk is None or not 0 <= time.monotonic() - chunk.decoded_at_monotonic < MAX_DECODED_AUDIO_AGE_SECONDS:
            return Response(status_code=204, headers={"Cache-Control": "no-store, max-age=0"})
        headers = {
            "Cache-Control": "no-store, max-age=0",
            "X-Open-EOS-Audio-Generation": str(chunk.generation),
            "X-Open-EOS-Audio-Age-Ms": str(max(0, int((time.monotonic() - chunk.decoded_at_monotonic) * 1000))),
            "X-Open-EOS-Audio-Sample-Rate": str(chunk.sample_rate),
            "X-Open-EOS-Audio-Channels": str(chunk.channels),
            "X-Open-EOS-Audio-Frames": str(chunk.sample_frames),
            "X-Open-EOS-Audio-Discontinuity": "1" if chunk.discontinuity else "0",
        }
        return Response(
            content=chunk.content,
            media_type=(
                f"audio/pcm;rate={chunk.sample_rate};channels={chunk.channels};format=s16le"
            ),
            headers=headers,
        )

    @router.get("/session/{session_id}/media", response_model=MediaList)
    def media(
        session_id: str,
        request: Request,
        response: Response,
        limit: int | None = Query(default=None, ge=1, le=1000),
        inventory: Literal["strict"] | None = Query(default=None),
    ) -> MediaList:
        session = manager.get(session_id)
        if inventory == "strict":
            if not isinstance(session, CcapiSession):
                raise unsupported("MEDIA_STRICT_INVENTORY", session.engine_name)
            items = session.list_media_strict(limit if limit is not None else 1000)
            response.headers["X-Open-EOS-Inventory"] = "complete-v1"
            response.headers["Cache-Control"] = "private, no-store, max-age=0"
            return MediaList(items=items)
        progressive = getattr(session, "list_media_progressive", None)
        if callable(progressive) and accepts_media_stream(request.headers.get("accept", "")):
            return media_listings.response(
                request, session_id, session, limit, progressive,
                lambda: manager.is_current(session_id, session),
            )
        return MediaList(items=session.list_media(limit))

    @router.post("/session/{session_id}/media", response_model=MediaItem, status_code=201)
    async def upload_media(session_id: str, request: Request, filename: str = Query(..., min_length=1)) -> MediaItem:
        session = manager.get(session_id)
        capabilities = session.capabilities()
        if CameraFeature.MEDIA_UPLOAD not in capabilities.supported:
            raise unsupported(CameraFeature.MEDIA_UPLOAD.value, session.engine_name)
        safe_filename, content_type, size_bytes = validate_upload_request(
            filename,
            request.headers.get("content-type"),
            request.headers.get("content-length"),
        )
        with tempfile.TemporaryDirectory(prefix="open-eos-upload-") as temporary_directory:
            temporary_path = Path(temporary_directory) / "payload"
            transferred = 0
            with temporary_path.open("wb") as destination:
                async for chunk in request.stream():
                    if not chunk:
                        continue
                    transferred += len(chunk)
                    if transferred > size_bytes:
                        raise BridgeError(
                            "UPLOAD_BODY_TOO_LARGE",
                            "Upload body is longer than Content-Length.",
                            status_code=400,
                        )
                    destination.write(chunk)
            if transferred != size_bytes:
                raise BridgeError(
                    "UPLOAD_BODY_TRUNCATED",
                    "Upload body is shorter than Content-Length.",
                    status_code=400,
                )
            upload = getattr(session, "upload_media", None)
            if not callable(upload):
                raise unsupported(CameraFeature.MEDIA_UPLOAD.value, session.engine_name)

            def upload_current(filename, source, size, media_type, cancelled):
                # Body staging does not admit a camera write. Bind dispatch and
                # its terminal cleanup to the same retirement guard as controls.
                with manager.camera_mutation(session_id) as current:
                    if current is not session:
                        raise BridgeError("SESSION_NOT_FOUND", "Camera session was not found.", status_code=404)
                    if cancelled is not None and cancelled.is_set():
                        raise BridgeError(
                            "UPLOAD_CANCELLED", "The media upload was cancelled before camera dispatch.",
                            status_code=409, feature=CameraFeature.MEDIA_UPLOAD.value, engine=session.engine_name,
                        )
                    return upload(filename, source, size, media_type, cancelled)

            return await _run_media_upload(
                request,
                upload_current,
                safe_filename,
                temporary_path,
                size_bytes,
                content_type,
            )

    @router.get("/session/{session_id}/media/{media_id}/thumbnail")
    def media_thumbnail(session_id: str, media_id: str) -> Response:
        content, content_type = manager.get(session_id).media_thumbnail(media_id)
        return Response(
            content=content,
            media_type=content_type,
            headers={"Cache-Control": "private, no-store, max-age=0"},
        )

    @router.get("/session/{session_id}/media/{media_id}/preview")
    def media_preview(session_id: str, media_id: str) -> Response:
        content, content_type = manager.get(session_id).media_preview(media_id)
        return Response(
            content=content,
            media_type=content_type,
            headers={"Cache-Control": "private, no-store, max-age=0"},
        )

    @router.get("/session/{session_id}/media/{media_id}/info", response_model=MediaItem)
    def media_info(session_id: str, media_id: str, response: Response, fresh: bool = Query(default=False)) -> MediaItem:
        session = manager.get(session_id)
        if fresh:
            if not isinstance(session, CcapiSession):
                raise unsupported("MEDIA_FRESH_METADATA", session.engine_name)
            item = session.media_info(media_id, fresh=True)
            response.headers["X-Open-EOS-Fresh-Metadata"] = "v1"
            response.headers["Cache-Control"] = "private, no-store, max-age=0"
            return item
        return session.media_info(media_id)

    @router.post(
        "/session/{session_id}/media/{media_id}/playback",
        response_model=MediaPlaybackTicket,
    )
    def issue_media_playback(session_id: str, media_id: str) -> MediaPlaybackTicket:
        session = manager.get(session_id)
        item = next((candidate for candidate in session.list_media() if candidate.id == media_id), None)
        if item is None:
            raise BridgeError("MEDIA_NOT_FOUND", "Camera media was not found.", status_code=404)
        if item.kind.casefold() != "video":
            raise BridgeError("MEDIA_NOT_VIDEO", "Only camera video items can be played.", status_code=422)
        item = session.media_info(media_id)
        if item.size_bytes <= 0:
            raise BridgeError(
                "MEDIA_SIZE_UNAVAILABLE",
                "The camera did not report a video size required for playback.",
                status_code=422,
            )
        if not has_playback_storage_capacity(
            item.size_bytes,
            shutil.disk_usage(Path(tempfile.gettempdir())).free,
        ):
            raise BridgeError(
                "MEDIA_PLAYBACK_STORAGE_UNAVAILABLE",
                "There is not enough free space to prepare this camera video for playback.",
                status_code=507,
                feature=CameraFeature.MEDIA_DOWNLOAD.value,
            )
        token = playback_tickets.issue(session_id, media_id)
        return MediaPlaybackTicket(
            url=f"/v1/media-playback/{token}",
            expires_in_seconds=playback_tickets.lifetime_seconds,
        )

    @router.put("/session/{session_id}/media/{media_id}/protection", response_model=MediaItem)
    def set_media_protection(
        session_id: str,
        media_id: str,
        update: MediaProtectionUpdate,
    ) -> MediaItem:
        return manager.get(session_id).set_media_protection(media_id, update.enabled)

    @router.put("/session/{session_id}/media/{media_id}/rating", response_model=MediaItem)
    def set_media_rating(session_id: str, media_id: str, update: MediaRatingUpdate) -> MediaItem:
        return manager.get(session_id).set_media_rating(media_id, update.value)

    @router.put("/session/{session_id}/media/{media_id}/rotation", response_model=MediaItem)
    def set_media_rotation(session_id: str, media_id: str, update: MediaRotationUpdate) -> MediaItem:
        return manager.get(session_id).set_media_rotation(media_id, update.degrees)

    @router.put("/session/{session_id}/media/{media_id}/archive", response_model=MediaItem)
    def set_media_archive(session_id: str, media_id: str, update: MediaArchiveUpdate) -> MediaItem:
        return manager.get(session_id).set_media_archive(media_id, update.enabled)

    @router.api_route("/session/{session_id}/media/{media_id}", methods=["GET", "HEAD"])
    async def download_media(
        session_id: str,
        media_id: str,
        request: Request,
        attempt: Literal["single"] | None = Query(default=None),
        validation: Literal["jpeg-v1"] | None = Query(default=None),
    ) -> Response:
        return await _run_media_preparation(request, lambda cancellation: media_response(
            session_id, media_id, request, inline=False, single_attempt=attempt == "single",
            jpeg_validation=validation == "jpeg-v1", cancellation=cancellation))

    @router.delete("/session/{session_id}/media/{media_id}", status_code=204)
    def delete_media(session_id: str, media_id: str) -> Response:
        manager.get(session_id).delete_media(media_id)
        return Response(status_code=204)

    @router.delete("/session/{session_id}", status_code=204)
    def delete_session(session_id: str) -> Response:
        playback_tickets.revoke_session(session_id)
        playback_cache.remove_session(session_id)
        manager.delete(session_id)
        return Response(status_code=204)

    application.include_router(router)
    application.mount("/app", StaticFiles(directory=STATIC_DIRECTORY), name="desktop-control-assets")
    return application


app = create_app()
