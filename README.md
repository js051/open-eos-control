# Open EOS Control

English | [Traditional Chinese](README.zh-TW.md)

Open EOS Control is an unofficial, open-source Canon EOS control project. It targets Canon EOS R6 Mark III first and is structured around PC, iOS, and Android clients that share the same camera-control concepts.

The current development preview is [v0.13.0](docs/releases/v0.13.0.md) in the main source tree; it has not been published. The latest published preview is [v0.12.0](https://github.com/js051/open-eos-control/releases/tag/v0.12.0). Development previews are intended for testing and contributor feedback, not production camera workflows.

The unreleased source adds explicit foreground JPEG delivery to Android Gallery for the current direct CCAPI connection (Android 10+). After two complete bounded starting inventories, newly observed JPEGs with stable fresh sizes are saved once through MediaStore, with queue progress and Stop/cleanup feedback. Existing files are excluded; a newly observed ID does not prove that the current shutter created it. Backgrounding or reconnecting never restarts delivery automatically. Camera Import artifact 1.1.0 / wire 1.0 remains unchanged. The current app-run list retains up to 100 finalized JPEG originals for explicit offline handoff to compatible Serein after stopping automatic delivery, with full local-byte/hash checks and exact-session receipts. iOS Live View now uses explicit buttons for tap-focus/white-balance selection; changing modes sends no camera command.

The iOS foreground JPEG source now adds per-run selection of a Files folder, separate private-preparation and external-copy results, and cancellation that waits for an admitted provider operation to settle. Native compilation, XCTest and device/provider validation are still pending; see the [implementation and validation scope](docs/validation/ios-foreground-files-delivery-2026-10-13.zh-TW.md).

Closing a PC or Android HTTP image preview cancels its client request. Android USB image reads and video preparation retain their existing completion behavior: media actions can remain busy after dismissal, and a late failure may appear globally. Cancelling a Bridge HTTP request does not prove that upstream camera I/O stopped. Original-file saving has separate cancellation ownership. Filters do not prove a complete card scan, and download history does not verify file existence or source checksums. New evidence is automated/fixture-based; physical-camera, phone, USB and third-party-provider validation remains pending. See the [release notes](docs/releases/v0.13.0.md) for upgrade notes, final evidence and remaining limitations.

The project is not CCAPI-only. CCAPI over Wi-Fi is the most validated backend. Android also has a standards-based USB/PTP backend and capability-gated Canon EOS controls. Android and iOS can both use the executable Desktop Bridge to control a camera connected to a PC by USB through the same camera contract. The Canon USB paths are grounded in pinned libgphoto2 behavior and covered by deterministic tests, but still require a recorded physical R6 Mark III validation. The PC bridge provides a tested API and responsive control UI through either open-source `gphoto2` USB or native HTTP CCAPI. Native Swift CCAPI and Desktop Bridge clients plus an iOS 17 SwiftUI app are implemented with English/Traditional Chinese UI and iPhone Simulator coverage; physical iPhone and camera validation remains.

## Project Shape

```text
open-eos-control/
  android/       Android app, Kotlin + Jetpack Compose
  bridge/        PC camera bridge and control UI, Python + FastAPI + gphoto2
  ios/           Native Swift camera core and iOS app workspace
  simulator/     Fake Canon CCAPI-compatible camera server
  docs/          Architecture, transport, and bridge notes
```

## Current Android App

Open `android/` in Android Studio.

The app currently includes:

- Direct CCAPI camera URL input with HTTP/HTTPS presets
- Optional CCAPI Basic Authentication credentials
- Camera HTTP and RTP sockets bound to the Wi-Fi route so cellular internet can remain enabled, with refreshed validated-default-network diagnostics
- Dev simulator preset
- Connect, refresh, and disconnect
- Camera identity, transport, profile, battery, and storage display, including card count, total/free bytes, and remaining shots when reported by CCAPI, USB/PTP, or Desktop Bridge
- Capability-gated Canon CCAPI recordable status on Android, iOS, and PC. Photo mode prefers the camera's current recordable-shot count, Video mode shows the exact remaining recording time, and both fall back to storage summaries when the camera does not advertise a valid `/shooting/information/recordable` response
- Capability-gated Canon CCAPI lens and temperature status on Android, iOS, and PC. A documented temperature restriction is refreshed before still capture, recording start, or Live View start; localized warnings explain the active restriction while stop/release actions remain available for safe cleanup
- Bounded, secret-redacted capability evidence showing the discovery source, a structural root/developer/identity attempt trace, protocol versions, advertised commands, writable settings, and operations that actually succeeded in the current session. The trace excludes response values, raw JSON, camera origins, credentials and exception text
- Session-scoped physical-camera validation on Android, iOS, and PC that exposes only advertised-and-observed features, requires a visible camera-side confirmation, rejects Simulator/Offline Preview evidence, and copies privacy-safe Markdown bound to the matching sanitized diagnostic by native SHA-256
- Capability-gated camera date/time synchronization across Android, iOS, and PC. Direct CCAPI requires advertised GET and PUT `/functions/datetime`, writes Canon's RFC 1123 value plus DST state, and verifies the camera readback. Direct Android USB writes an advertised Canon EOS `UTCTime (0xD17C)` or `CameraTime (0xD113)` UINT32 through `SetDevicePropValueEx` and requires a matching property event. Desktop Bridge USB requires an advertised writable libgphoto2 `syncdatetimeutc`/`syncdatetime` action paired with `datetimeutc`/`datetime`, then forces a fresh config readback within ten seconds of the operation interval.
- Android USB/PTP permission, interface diagnostics, real PTP sessions, identity, storage, media listing/thumbnail/download/deletion, capability-gated standard `SendObjectInfo`/`SendObject` media upload with exact readback, descriptor-gated standard MTP media rating, advertised standard still capture/property control, capability-gated Canon `GetEvent` body-control and camera-clock synchronization, a Phone/Memory card capture selector with Canon host-RAM JPEG/RAW transfer into app-private Media, and Canon EOS remote release, half-press, native AF-ON with guaranteed cancel, shooting mode, ISO/Tv/Av/WB, exposure compensation, color temperature, white-balance shifts, color space, aspect ratio, power-zoom speed, Auto Power Off, Auto Lighting Optimizer, High ISO noise reduction, AEB, event-verified movie start/stop, bounded Owner/Artist/Copyright/Nickname metadata with exact readback, AF operation/method, Continuous AF, drive, metering, Picture Style, per-card RAW/cRAW/JPEG image quality, Movie Servo AF, focus drive, and JPEG Live View
- Desktop Bridge discovery, Bearer authentication, multi-camera selection, sessions, dynamic capabilities/settings, capture, AF-ON, Live View, focus drive, and ability-gated media thumbnails/upload/download/deletion with transfer progress and cancellation. Direct CCAPI additionally exposes file protection, archive state, 0-5 rating and 0/90/180/270 display rotation only when the camera advertises contents `PUT`, and verifies every change through `kind=info` readback; it does not claim an unverified upload endpoint. The libgphoto2 path enables upload only from runtime File Upload and writable-storage evidence, then verifies the fresh camera listing. It also includes runtime-probed `gphoto2 --wait-event` body/media synchronization, R6 Mark III autofocus drive/cancel actions, per-card image quality, WB shifts, aspect ratio, power-zoom speed, safe Auto Power Off and Auto Lighting Optimizer choices, and a selectable Capture Target that either shoots to card or atomically transfers host-RAM captures into the Bridge media library
- Live view frame display with auto/manual refresh and FPS control
- Android Live View monitoring assists provide imported 3D `.cube` LUT preview, histogram or luma waveform, zebra, false color, focus peaking, frame guides, safe areas, and anamorphic desqueeze. Decoded JPEG/USB/Bridge processing is bounded and conflated. The native RTP candidate connects MediaCodec to a GLES LUT renderer and captures bounded immutable post-LUT pixels from the same GPU draw; stale or unavailable analysis is explicit. Unsupported color paths retain an honest LUT fallback status.
- iOS provides the same monitoring tools for decoded JPEG/Bridge frames and a native RTP decode/Core Image LUT/sample-buffer pipeline with bounded work and retained-frame identity checks. Scopes analyze post-LUT output; geometric guides and desqueeze do not require pixel analysis. Native rendering/UI acceptance has outstanding exact-head failures and later unvalidated corrections on both mobile platforms; see [native RTP validation](docs/validation/native-rtp-lut-2026-10-14.md). Physical-camera color and performance remain unverified.
- The PC control UI applies imported 3D `.cube` LUTs through a floating-point WebGL2 3D texture with explicit trilinear interpolation and the same bounded 120x80 analysis to decoded Bridge frames and local UVC/HDMI video inputs. Its monitoring dialog provides the same histogram/luma-waveform choice, zebra, false color, focus peaking, frame guides, safe areas, and anamorphic desqueeze without changing camera commands or reported capture results. Local video can replace only the viewfinder while the Bridge session continues to control the camera; device IDs/labels and LUT filenames/titles remain memory-only and are omitted from diagnostics. Camera media downloads expose byte progress and cancellation; ordinary files use a streamed browser-download fallback, while unknown or 64 MiB-plus files use direct temporary-file-backed writes when the browser supports them.

LUT import is deliberately a bounded 3D-only `.cube` subset: sizes 2 through 64, red-fast table rows, `DOMAIN_MIN`/`DOMAIN_MAX` or `LUT_3D_INPUT_RANGE`, finite values, and trilinear display interpolation. Combined 1D/shaper LUTs and files larger than 16 MiB are rejected with an explicit error. No Canon or third-party LUT is redistributed.
- Capability-gated Canon CCAPI Live View on Android, iOS, and PC with an `AUTO -> RTP H.264 -> persistent multipart JPEG -> JPEG polling` preference order and a 1-30 FPS display/output cap. JPEG and multipart require a same-version regular `POST /shooting/liveview` start plus an explicit general stop strategy: matching `DELETE`, or Canon's documented POST-off payload when the camera advertises only POST. Multipart additionally requires `GET`/`DELETE /shooting/liveview/multipart`, continuously drains camera data while keeping only the newest bounded complete JPEG, treats a rejected multipart DELETE as best-effort while still sending the general stop, and falls back only in AUTO. A first-frame HTTP 503 `Mode not supported` conditionally retries JPEG at `small`; it does not permanently infer a size from the model. RTP uses routed UDP, RFC 3550/RFC 6184 handling and native mobile display or PyAV decode on PC. Android additionally requires a decodable SPS/PPS-backed key frame within five seconds, cleans up before AUTO fallback, and reports video packet/access-unit/keyframe readiness. Sources appear only when their complete advertised lifecycle and local decoder/route requirements are available
- Dynamic Photo-mode Live View magnification on Android, iOS, and PC. Direct CCAPI requires same-version `GET`/`PUT /shooting/settings/lvzoom`, accepts only Canon's exact string `1`/`5`/`10` ability, sends a string value, and confirms every write with GET readback. Android USB/PTP and libgphoto2 remain limited to their independently verified 1x/5x controls; no backend invents 10x support
- ISO, shutter, aperture, white balance, and dynamic advanced settings, including camera-advertised Canon CCAPI RAW/JPEG/HEIF image quality, bounded B/A/M/G white-balance shift, and official 0-100 zoom control when the camera advertises matching GET/POST operations. Zoom uses an integer POST and stays hidden on ordinary EOS/lens combinations that do not expose the endpoint
- Capability-gated Canon CCAPI dual-card selection on Android, iOS, and PC. Photo and Video expose separate still-image and movie card controls only when the camera advertises matching same-version GET/PUT endpoints and a valid subset of `none`, `card1`, and `card2`; writes preserve those exact protocol values and malformed or single-choice responses stay hidden
- Capability-gated Canon CCAPI file naming on Android, iOS, and PC. The feature appears only when one API version advertises all seven documented GET/PUT resources and every current value and ability validates. Photo exposes still filename mode and two custom prefixes; Video exposes index, reel, clip and the user-defined name. Writes preserve Canon's endpoint-specific string/integer payloads and require a complete verified readback; USB/PTP and libgphoto2 do not claim an inferred equivalent
- Capability-gated Canon CCAPI sound recording level on Android, iOS, and PC. Video settings expose a 0-63-style discrete slider only after a matching same-version GET/PUT pair returns a valid bounded integer range; writes re-read that range and send Canon's integer `value`, while Still mode, non-manual sound recording, recording-in-progress, malformed and stale states remain real unavailable/error states
- Capability-gated Canon CCAPI sound recording mode, wind filter, and attenuator on Android, iOS, and PC. Video settings expose only camera-advertised documented string choices from matching same-version GET/PUT endpoints, re-read abilities before writes, and preserve busy, recording, Still-mode, or disabled-audio failures
- Capability-gated Canon CCAPI camera beep and display-off timeout on Android, iOS, and PC. More Settings exposes only documented values returned by matching same-version GET/PUT endpoints, re-reads both resources before every exact string write, and keeps malformed, stale, single-choice, cross-version, busy, or recording states unavailable or as real failures
- Capability-gated Canon CCAPI Auto Power Off and immediate camera sleep on Android, iOS, and PC. Timed choices accept only documented `30`/`60`/`120`/`180`/`300`/`600`/`disable` values from an exact same-version GET/PUT pair and re-read the live ability before writes. The special `immediately` value never appears in that selector; it becomes a separate confirmation-gated action only when explicitly advertised, stops local Live View work, and disconnects after the camera accepts HTTP 202. libgphoto2 and Android USB retain their proven timed controls but do not claim an unverified immediate-sleep command
- Confirmation-gated Canon CCAPI sensor cleaning on Android, iOS, and PC. The action appears only for an advertised `POST /functions/sensorcleaning`, sends Canon's strict boolean power-off option, requires HTTP 200, and restores Live View after ordinary cleaning or disconnects after clean-and-power-off. libgphoto2 and Android USB do not claim an unverified equivalent command
- Capability-gated Canon CCAPI focus bracketing on Android, iOS, and PC. Photo settings expose the root enable switch, 2-999-style shot-count slider, focus-increment slider, and exposure smoothing only after the camera advertises matching same-version GET/PUT resources and returns valid documented values; clients re-read all four resources before every exact string or integer write, while Movie mode, busy/shooting states, malformed abilities, and stale values remain real unavailable/error states
- Capability-gated Canon CCAPI movie quality, high frame rate, cropping, and recording format on Android, iOS, and PC. Video settings require exact same-version GET/PUT pairs, validate camera-advertised string abilities, and re-read all advertised movie resources before each write. Canon movie-quality tokens are shown as readable size/frame-rate/compression summaries while writes preserve the exact raw token; Still mode, recording, malformed, stale, and cross-version states remain unavailable or real failures
- System, English, or Traditional Chinese language selection, including localized camera-advertised setting values while preserving exact protocol values for writes
- A fixed bottom Photo/Video mode selector keeps the active capture context visible beside the shutter. It prefers Canon's distinct same-version `GET`/`POST /shooting/control/moviemode` contract when advertised, otherwise writes only a matching camera-advertised shooting-mode value, and remains an App context when neither safe path exists. Movie Mode sends `{"action":"on|off"}` and is separate from `recbutton` recording start/stop. Its labels and short selection underline rotate inside fixed, edge-inset 48dp hit targets, so a sideways device never turns a full-width selection rectangle into a clipped vertical block. Mode and exposure writes lock while in flight, then align to the camera-confirmed value so rejected or overlapping requests never appear applied.
- Camera-style orientation that locks the app to the device's natural display axis, keeps capture and settings geometry fixed, and rotates only direction-aware content. The Activity reads Android's public auto-rotate policy before starting its foreground orientation listener, applies observed Quick Settings changes even while the shade owns focus, reconciles again on focus return, and disables the listener completely while rotation lock is active. Compact HUD labels and exposure values rotate inside fixed square control slots; battery and storage use icon-over-value atoms, while accessibility descriptions and a readable status panel retain the full camera, battery, storage, and setting values. Complete viewfinder guidance uses a centered stacked layout at 0/180 degrees and a bounded inline layout at 90/270 degrees without dropping localized copy. Scrollable settings remeasure against swapped axes across the full fixed panel; full capability warnings, long errors, dialogs, and the action menu use their own bounded readable panels without moving the shutter, exposure rail, or toolbar.
- REC start/stop
- Canon coordinate Tap AF through advertised `PUT afframeposition`, using detailed Live View image geometry instead of guessed normalized camera coordinates
- Canon Click White Balance through advertised `POST clickwb`, using the same detailed Live View geometry and a Focus/White Balance tap-action selector
- Independent AF-ON through camera-advertised CCAPI autofocus or Canon USB `DoAf`/`AfCancel`, with a balanced half-press fallback when the dedicated USB pair is unavailable
- Advertised manual shutter half-press with guaranteed release
- Capability-gated Bulb long exposure on CCAPI, Android USB/PTP, Desktop Bridge, PC, and iOS: the central shutter switches to timed start/stop only in a camera-advertised Bulb mode, suspends active JPEG polling while held, and retries or performs best-effort release during cleanup
- Camera media browsing defaults to a bounded **Recent** scope across Android, iOS, and PC: clients request 61 newest items, display 60, and disclose when more remain. **Full card** performs the complete paged traversal without fixed item, page-count, or directory-depth cutoffs. Traversal validates same-origin resources, fairly samples sibling photo/video containers, detects container cycles, rejects malformed page counts and remains cancellable on mobile. A limited direct-CCAPI request stops leaf pagination early; libgphoto2 still completes its single recursive CLI listing before returning a bounded response. Mobile retains at most 96 thumbnails in an LRU cache; PC renders 72 items per page and retains at most 96 revocable thumbnail URLs, so a large card does not turn every result into a simultaneous UI node or decoded image. Full-screen image/RAW display previews and Android, iOS and PC video playback use cancellable byte-range streaming instead of whole-file memory buffering. PC browser, Android and iOS Desktop Bridge playback use one random, 15-minute capability URL per open video so repeated seeks share the same staged file; the URL is scoped to one session and media item, same-origin validated by both native clients, excluded from diagnostics, revoked after the last active stream closes, and invalidated when the session ends. Capability-gated Android USB/PTP and Desktop Bridge JPEG/PNG previews remain bounded to 32 MiB. Downloads and picker uploads stream with progress/cancel; deletion requires confirmation; Canon CCAPI protection, archive state, rating and display rotation require verified readback. Android direct USB upload requires standard PTP `SendObjectInfo`/`SendObject`, writable card storage, a camera-advertised matching format, exact bytes and ObjectInfo readback. Desktop Bridge upload requires runtime libgphoto2 File Upload evidence and a verified fresh name/size match; Android, iOS and PC hide it otherwise, and direct CCAPI never receives a guessed upload request. Android direct USB supports standard PTP card-file protection only when the camera advertises `SetObjectProtection`, with exact ObjectInfo readback. It also supports standard MTP `Rating (0xDC8A)` only after all four object-property operations are advertised, the exact object format reports a writable `UINT16` descriptor that permits `0/20/40/60/80/100`, and a real card object value is read successfully. Five UI stars map to those six wire values; non-integral values remain unknown, and every write requires exact same-handle readback. Unknown states and app-private Phone captures expose no unsupported action. USB archive/display rotation and libgphoto2 media metadata writes remain unavailable; the separately verified camera Owner/Artist/Copyright/Nickname settings are not media-item edits.
- Read-only media details remain available even when metadata writes are unsupported. Android USB/PTP and Desktop Bridge preserve known MIME type, exact size and original pixel dimensions without guessing missing values.
- A single camera item or Android media multi-selection can be handed to a compatible Serein receiver. Open EOS Control fully stages and hashes each original, grants temporary read-only `content://` access, and accepts only an exact-session verified receipt without deleting or modifying camera media.
- The in-development saved-JPEG list retains the latest 100 originals published to Gallery during this app session. After explicit foreground-import Stop, selected originals can reach a compatible Serein receiver even while the camera is disconnected, using local length/hash checks and one shared handoff owner. Clearing removes references only. See the [validation scope](docs/validation/android-saved-jpeg-handoff-2026-10-07.zh-TW.md); runtime and real-device evidence have distinct gates.

Default direct camera presets:

```text
http://192.168.1.2:8080
https://192.168.1.2:443
```

Use the IP and port shown by the camera CCAPI setup screen when testing with a real camera.

On Android, direct-camera HTTP and RTP use the Wi-Fi `Network` that can route to the camera instead of binding the whole app process. Mobile data can stay enabled for other internet traffic. Refresh in Debug re-reads the selected camera route, its current availability, cellular validation, system-default transport and system-default validation; `wifiCellularCoexistence=true` means the bound camera Wi-Fi is still present while Android currently has a validated cellular default network. The app does not claim coexistence from radio availability alone, and connection fails clearly when no Wi-Fi route reaches the camera.

When connecting directly to a camera over HTTPS, the Android app requires a certificate trusted by the system and valid for the address you enter. Installing the camera's self-signed certificate in the phone's user credential store does not make this app trust it. If the camera also offers HTTP, use its advertised HTTP address only on an isolated camera network. If it offers only HTTPS with a self-signed certificate, this version cannot connect directly; there is no per-camera trust setting. See the [EOS R5 Mark II report](https://github.com/js051/open-eos-control/issues/243) and [Android's certificate trust defaults](https://developer.android.com/privacy-and-security/security-config#CustomTrust).

For Android Emulator plus local simulator:

```text
http://10.0.2.2:18080
```

For a physical Android device with the local simulator, run the simulator on the computer and enter the computer LAN IP:

```text
http://<computer-lan-ip>:18080
```

Android gallery downloads use `Pictures/<camera model>/` for system-recognized images/videos on Android 10+, matching the observed Camera Connect destination. Original bytes and embedded metadata are preserved. Unsupported formats (including CR3 on some phones) and Android 8/9 use the system file picker; **Save to another folder** remains available. RAW display in third-party photo apps is not guaranteed. See [scope and evidence](docs/validation/android-gallery-downloads-2026-09-08.zh-TW.md).

## Build And Test

This repo includes `android/local.properties.example`. A local `android/local.properties` can point at your SDK path, but it is intentionally ignored by git.

On this Windows dev machine, use the helper script so Gradle runs with Android Studio's bundled JDK 17:

```powershell
.\scripts\android-gradle.ps1 :app:testDebugUnitTest
.\scripts\android-gradle.ps1 connectedDebugAndroidTest
.\scripts\android-gradle.ps1 :app:assembleDebug
```

`connectedDebugAndroidTest` requires a running Android emulator or attached device. The Compose suite covers connection, control, Debug, media, language selection, offline preview, and primary-control visibility at 360 x 800 portrait, 800 x 360 landscape, and 1.5x font scale.

To include the real Android UI-to-HTTP Simulator path, start the fake camera in a second terminal and require it from the instrumentation run:

```powershell
Set-Location simulator
python -m pip install -e .
python -m uvicorn main:app --host 0.0.0.0 --port 18080
```

```powershell
.\scripts\android-gradle.ps1 connectedDebugAndroidTest `
  -Pandroid.testInstrumentationRunnerArguments.requireSimulator=true
```

This runs two required paths through `10.0.2.2`. The Simulator preset covers the complete app control workflow, including decoded Live View, exposure, capture, focus, recording, Bulb, media preview/delete, and disconnect. A separate HTTP-preset workflow explicitly disables the Simulator shortcut and requires Canon-style `/ccapi` discovery, versioned ISO/capture/JPEG endpoints, Canon 1.1 event polling, camera-side ISO synchronization without manual refresh, and GET/DELETE cleanup. Affected pull requests run both paths; `main` acceptance verifies the successful PR tree instead of rerunning the product suite. They remain deterministic protocol evidence rather than physical-camera acceptance.

The debug APK is written to:

```text
android/app/build/outputs/apk/debug/app-debug.apk
```

GitHub Actions selects affected Android, iOS, Desktop Bridge, Windows, Simulator and contract jobs from each pull request’s changed paths. Version declarations trigger the relevant platform jobs, while unchanged standalone iOS Core can be intentionally skipped; prior passing exact-source Core evidence is identified separately. Superseded runs for the same pull request are cancelled, and the single `ci-complete` check is the authoritative PR-ready result.

Development releases are built entirely by GitHub Actions without repeating the same full matrix on PR, `main`, and tag. Successful PR jobs produce immutable Bridge and Windows candidates. `Main acceptance` verifies that the squash-merged Git tree exactly matches that successful PR. Only a product-version change then adds the persistent-development-signed Android APK, reuses the tested Bridge/Windows/contract payloads, records all six payloads in `BUILD-PROVENANCE.json`, and uploads one commit-addressed candidate. A matching `vX.Y.Z` tag can publish only that accepted candidate, release notes, and SHA-256 checksums as a GitHub prerelease. See [the development workflow](docs/development-workflow.md) for the state model and release procedure.

The iOS app is compiled and tested on an iPhone Simulator, but the release does not include an installable IPA. Physical-device distribution requires an Apple Developer team, a distribution certificate, and a matching provisioning profile; none of those signing credentials are stored in this public repository.

## iOS App And Camera Core

`ios/OpenEOSCore` is a Swift Package that implements native CCAPI and authenticated Desktop Bridge clients. The CCAPI path discovers camera-advertised API versions and operations from Canon's same-origin full `url` entries or relative `path` entries. It supports complete polling and persistent multipart JPEG Live View lifecycles and, when the camera advertises both RTP operations, validates Canon SDP plus RFC 3550/RFC 6184 H.264 access units and owns exact RTP start/stop cleanup. The Bridge path validates the service, scans USB cameras, owns session lifecycle, and maps dynamic capabilities into the same models. Both paths capability-gate settings and commands and support the advertised subset of Live View, still capture, camera clock synchronization, timed Bulb start/stop, independent autofocus, half-press, recording, focus, media listing/thumbnail/download/deletion, and versioned diagnostics with bounded capability evidence, advertised/observed validation differences, and redacted credentials and camera serials. Full-card direct CCAPI media traversal has no fixed item, page, or directory-depth limit; bounded recent traversal stops completed media leaves early while still sampling sibling photo/video containers. Completed pages are published while traversal continues and a manual load can be cancelled. The package includes deterministic HTTP contract tests and is compiled by the macOS GitHub Actions job:

```bash
cd ios/OpenEOSCore
swift test
```

`ios/OpenEOSControl` is the iOS 17 SwiftUI app. It provides direct CCAPI connection or Desktop Bridge URL/token, USB camera scanning and selection, offline UI preview, capability-gated Photo/Video controls, manual focus drive when advertised, polling/multipart JPEG or advertised RTP H.264 Live View, exposure sheets, a Recent/Full card media grid with filters and date groups that remains usable while direct CCAPI pages arrive, zoomable image previews, authenticated AVFoundation byte-range video playback, file-backed media transfer with real byte progress and cancellation, confirmation-gated deletion, redacted diagnostics, manual language selection, and safe portrait/landscape layouts. RTP uses a same-subnet Wi-Fi IPv4 address, Wi-Fi-only Network.framework UDP listeners and native sample-buffer rendering; multipart uses a streaming URLSession delegate and latest-frame conflation. AUTO closes failed sources in RTP, multipart, polling order, and FPS remains a 1-30 display cap. Bridge tokens and CCAPI passwords remain in memory. Whole-window upside-down rotation stays disabled while key controls can rotate with physical device orientation.

On a macOS host with Xcode and XcodeGen:

```bash
brew install xcodegen
cd ios/OpenEOSControl
xcodegen generate
open OpenEOSControl.xcodeproj
```

GitHub Actions builds an unsigned Simulator app bundle, verifies icon/localization/network/orientation metadata, runs the app unit tests, and exercises iPhone Simulator UI workflows. The accepted v0.11.0 product source passed 14 flow methods plus one geometry method covering 14 boundary cases; the release notes identify its exact head and run. The Simulator-preset network workflow drives the production SwiftUI -> `CameraAppState` -> `OpenEOSCore` path through decoded Live View, exposure, capture, focus, recording, Bulb, media preview/delete, and disconnect. A separate HTTP-preset workflow explicitly selects the Canon client contract and requires `/ccapi` discovery, versioned JPEG Live View, Canon 1.1 long polling, camera-side ISO and still-capture synchronization without manual refresh, and GET/DELETE cleanup. Event refreshes cannot overwrite a newer interactive operation and wait for active media work before re-reading. The workflow intentionally sets `CODE_SIGNING_ALLOWED=NO`, so this build cannot be installed on a physical iPhone and is not published as an IPA. Deterministic Simulator evidence does not replace an on-device iPhone and EOS R6 Mark III validation record. See [docs/ios-ccapi.md](docs/ios-ccapi.md) for details.

## Camera Import Contract

The [Android handoff review and optional receiver profile](docs/validation/android-camera-import-review.zh-TW.md) cover verified reuse of saved photos, paired RAW/JPEG batches and retrying only confirmed failures. The profile is separate from the wire contract.

Android [Photography tools](docs/validation/android-photography-tools.zh-TW.md) can open a shared post or reply, product support, and a selected recipe in a compatible editor. These optional features do not require an account to operate the camera. No photo, diagnostic, or post is uploaded by the camera app.

**Shoot with a reference (Android, in development).** Choose a local photo in Photography tools, then compare it with Live View or adjust its overlay opacity. Camera settings stay manual. A compatible monitoring LUT and the reference affect the preview only. The local workflow works offline; testing with a real, author-approved community post is still pending.

`contracts/camera-import/v1` defines the versioned boundary for handing camera media to a catalog or editing application. Open EOS Control retains ownership of CCAPI/PTP/Bridge sessions, capability discovery, camera media representations, resumable transfers, and transport integrity evidence. A consumer such as Serein owns staging, full content hashing, atomic catalog commits, RAW/JPEG development, sidecars, export, and long-term library management. Android can hand a single item or a multi-selection to an installed compatible receiver through temporary read-only grants and validates the returned receipt batch before reporting success.

Development previews starting with v0.6.0 include a JSON Schema/fixture ZIP and a pure Kotlin contract JAR. Both use their own contract artifact version and are included in release provenance and checksums. The contract rejects transport locators and private identities, treats grouping as a hint, permits exact duplicate decisions only from a trusted full strong checksum or a consumer-computed full SHA-256, and never allows an import receipt to authorize camera-media deletion. See the [contract README](contracts/camera-import/v1/README.md).

## Desktop Bridge

The public Bridge also reports a fail-closed `edsdk` engine backed only by a versioned SDK-neutral Python provider contract. No working provider or Canon SDK material is bundled, so real EDSDK control remains research; see [the EDSDK provider boundary](docs/edsdk-provider.md).

The bridge is an executable local service and PC control app. It controls USB cameras through `gphoto2`, or connects directly to a camera's wireless CCAPI endpoint without requiring `gphoto2`. Its API and built-in UI expose capability-gated identity, status, settings, still capture, timed Bulb start/stop, AF-ON, half-press, recording, focus drive, coordinate Tap AF or Click White Balance when supported by the selected engine, JPEG or advertised RTP H.264 Live View, lazy authenticated media thumbnails, streaming downloads, confirmation-gated deletion, and versioned diagnostics with advertised/observed validation differences while excluding credentials and camera serials. The libgphoto2 settings map includes R6 Mark III WB shifts, per-card image quality, aspect ratio, power-zoom speed, Auto Power Off, and Capture Target; values still require writable camera-advertised choices, the undocumented `0xFFFFFFFF` power sentinel is rejected, and one-choice advanced controls stay hidden. `Memory card` uses the camera's card capture path. `Internal RAM`/`SDRAM` requires advertised image capture and uses gPhoto2's capture-and-download lifecycle; files remain hidden in same-volume staging until the command has downloaded and removed the camera-side temporary object, then move atomically into the Bridge media library for thumbnail, streaming download, and deletion. Direct CCAPI RTP validates Canon SDP, receives RFC 3550/RFC 6184 H.264 over a routed UDP socket, decodes every access unit through PyAV/FFmpeg, and emits FPS-capped JPEG frames through the existing authenticated Bridge endpoint. When the SDP also advertises in-band RFC 6416 `MP4A-LATM/48000`, a separate PC-only receiver decodes bounded 48 kHz stereo PCM for user-gesture WebAudio playback; audio failure remains independent of video. Direct CCAPI AF-ON uses the advertised `POST /shooting/control/af` start/stop contract; libgphoto2 USB prefers the runtime `autofocusdrive`/`autofocuscancel` pair and falls back to balanced half-press. Coordinate Tap AF and Click White Balance map normalized UI input through Canon `flipdetail` image geometry before sending integer `PUT afframeposition` or `POST clickwb` commands. The UI supports English, Traditional Chinese, and responsive desktop/narrow layouts. No product runtime uses a fake camera engine; deterministic fakes live only in bridge tests.

On Windows x64, download `open-eos-control-bridge-windows-x64-X.Y.Z.exe` from a release and run it directly. It contains the Python runtime, PyAV/FFmpeg, and the browser control UI. The loopback control page opens after the embedded service is ready; keep the console window open while using the app, and close it to stop the service. `--no-browser` disables automatic browser launch. No Python installation is needed for wireless CCAPI or local UVC/HDMI preview. USB camera control still requires a working system `gphoto2` engine.

The wheel remains the cross-platform and development path:

```powershell
cd bridge
python -m venv .venv
.\.venv\Scripts\python.exe -m pip install -e ".[dev]"
.\.venv\Scripts\open-eos-bridge.exe
```

For USB discovery, verify the optional host dependency separately with `gphoto2 --auto-detect`.

On Windows, the Bridge prefers a native `gphoto2` executable and automatically uses `wsl.exe --exec gphoto2` when native gphoto2 is absent. Set `OPEN_EOS_GPHOTO2_WSL_DISTRO` when the desired WSL 2 distribution is not the default. Windows USB devices are not exposed to WSL directly, so the host also needs `usbipd-win` and the Canon device must be bound and attached to WSL. Run the read-only doctor before changing the machine:

```powershell
.\scripts\windows-gphoto2-doctor.ps1
.\scripts\windows-gphoto2-doctor.ps1 -Json
```

The Bridge health response distinguishes a missing distribution, missing WSL gphoto2, missing `usbipd-win`, and a ready WSL runner. The doctor prints the corresponding commands but never installs a distribution, driver, or package by itself. Microsoft notes that a USB device attached to WSL is unavailable to Windows until detached.

Host-RAM captures are stored under the platform user-data directory by default: `%LOCALAPPDATA%\OpenEOSControl\Captures` on Windows, `~/Library/Application Support/OpenEOSControl/Captures` on macOS, or `${XDG_DATA_HOME:-~/.local/share}/open-eos-control/captures` on Linux. Set `OPEN_EOS_CAPTURE_DIR` to an absolute path to choose another location. The path is not returned by the API or included in diagnostics; only opaque media IDs are exposed.

Open [http://127.0.0.1:18181/](http://127.0.0.1:18181/) for the PC control UI. Choose **USB camera** to scan with `gphoto2`, or **Wireless CCAPI** and enter the camera origin such as `http://192.168.1.2:8080`. Optional camera Basic Auth credentials are supported. The UI only enables advertised controls; Bridge tokens and camera passwords stay in memory and are excluded from diagnostics. Language, camera URL, and username may be remembered locally.

After connecting a camera-control session, **Preview input** can switch the viewfinder to a local UVC camera or HDMI capture card. The browser requests video only and may show its camera-permission prompt on first use. Run the UI on the default loopback URL or HTTPS, choose the desired **Video device**, then start the preview. Switching source/device, disconnecting, or closing the page stops all local media tracks. Canon coordinate Tap AF, Click White Balance and focus magnification remain unavailable for local video because it carries no Canon Live View geometry; the current libgphoto2 focus-drive path also requires camera-side Live View. The implementation is test-covered, but physical R6 Mark III UVC and HDMI capture-card validation remains.

The default service listens only on `127.0.0.1:18181`. The Android connection screen can use `http://10.0.2.2:18181` from an emulator. A physical phone requires an explicit LAN bind and Bearer token:

```powershell
$env:OPEN_EOS_BRIDGE_TOKEN = "replace-with-a-long-random-token"
.\open-eos-control-bridge-windows-x64-X.Y.Z.exe --host 0.0.0.0 --no-browser
```

The wheel command can instead use `OPEN_EOS_BRIDGE_HOST=0.0.0.0` with the same token. The standalone executable deliberately has no token command-line option, so credentials do not appear in the process list.

Choose **Desktop Bridge** on the Android or iOS connection screen, enter the computer LAN URL and the same token, then scan and select the camera. The token is kept only in process memory and is never persisted or included in diagnostics. Direct iOS USB/PTP remains a research item; this Bridge path is the implemented iPhone/iPad route to a PC-attached USB camera.

The USB CLI adapter uses persistent `gphoto2 --capture-movie --stdout` MJPEG, accepts a 1-30 FPS output cap, and automatically falls back to bounded per-frame `--capture-preview` at up to 5 FPS when the persistent command fails. Camera-control commands close the movie process before accessing the camera and the next frame request starts it again; diagnostics preserve the effective transport and fallback reason. Requested FPS is not a promise that the camera and USB link will sustain that rate. The CCAPI engine also advertises 1-30 FPS, defaults the UI to 15 FPS, retries without `liveviewsize` after HTTP 400, conditionally retries `small` only when the first JPEG frame returns HTTP 503 `Mode not supported`, and reports the effective size plus observed FPS. When discovery advertises Canon's RTP endpoints, PyAV and a routed local IPv4 receiver are available, `AUTO` prefers RTP, then multipart, then JPEG; every failed source is cleaned before fallback, while explicit RTP reports the real error. The FPS value caps decoded JPEG output because Canon's RTP start body has no encoder-FPS field. Android, iOS, and PC RTP audio are exposed only for advertised in-band `MP4A-LATM/48000`; explicit `cpresent=0`, unsupported codecs/rates, bind failures and decode errors are reported without claiming playback or stopping video. Mobile audio is independently received and parsed even while muted, starts decoding/playback only after an explicit user toggle, and mutes again when the app enters the background. Same-origin discovery, settings, capture, guaranteed shutter release, recording, detail-metadata-backed Tap AF/Click WB under both sources, bounded JPEG/RTP video/audio decoding, media traversal/download/deletion, auth handling, and capability gates are automated-test covered. The browser workflow also supports Auto/RTP/JPEG selection, default-muted camera audio, English/Traditional Chinese, and desktop/narrow layouts. A 2026-08-11 R6 Mark III camera-Wi-Fi validation advertised RTP but rejected its start with HTTP 503; the integrated PC engine then selected multipart, returned a complete JPEG, and stopped with POST-off. Explicit JPEG also returned a complete medium frame in a subsequent run. Physical Android/iOS RTP audio/video and USB throughput validation remain required.

## Fake Camera Simulator

```bash
docker compose up --build
```

Simulator URL:

```text
http://localhost:18080
```

Useful endpoints:

- `GET /ccapi`, Canon-style `/ccapi/ver100/...` controls, and cancellable `/ccapi/ver110/event/polling`
- `GET /health`
- `GET /ccapi/info`
- `GET /ccapi/status`
- `GET /ccapi/capabilities`
- `PATCH /ccapi/exposure`
- `PATCH /ccapi/white-balance`
- `POST /ccapi/clock/sync`
- `POST /ccapi/capture/still`
- `POST /ccapi/record/start`
- `POST /ccapi/record/stop`
- `POST /ccapi/bulb/start`
- `POST /ccapi/bulb/stop`
- `POST /ccapi/focus/tap`
- `POST /ccapi/focus/drive`
- `POST /ccapi/whitebalance/click`
- `POST /ccapi/shutter/half-press`
- `POST /ccapi/shutter/release`
- `GET /ccapi/media`
- `GET /ccapi/media/{itemId}`
- `DELETE /ccapi/media/{itemId}`
- `GET /ccapi/liveview/frame`

The required Android device workflows use the test-only reset/state/mode endpoints to assert that production UI actions reached the backend. The Simulator-preset path covers Live View, exposure, still/movie capture, Tap AF, Click WB, AF-ON, half-press, focus drive, Bulb, media preview and deletion. The HTTP-preset path uses the same loopback service but explicitly selects the production Canon discovery and versioned endpoint contract, including event-driven external ISO synchronization. The PC browser workflow likewise connects through Canon-style discovery and versioned CCAPI routes, then drives the production browser UI, FastAPI service, and `CcapiEngine` while asserting backend state. It also performs camera-side ISO and capture changes outside the PC UI, requiring Canon long-poll events to refresh the exposure strip and open media view without manual refresh, followed by explicit DELETE cleanup on disconnect. These reproducible Simulator paths do not replace the physical R6 Mark III validation record.

## Roadmap

Start with the [Android closed-test plan](docs/android-play-readiness.md). The first test covers connecting, shooting, finding the new photo and saving the original. It does not require a companion app or a Guzzzi account.

The [photography workflow](docs/photography-workflow.md) adds optional editing in Serein, original works on Guzzzi and authorized references for the next shot. See [feature status](docs/feature-status.md) for implementation evidence.

- Revalidate the R6 Mark III's now-advertised RTP H.264 path with Android's bounded first-video check and packet/access-unit/keyframe diagnostics; retain another fully advertised Live View source when RTP does not become ready.
- Validate the implemented Android USB/PTP standard and Canon EOS clock synchronization, host-RAM JPEG/RAW transfer, card capture, remote-release/exposure/color/bracketing/movie/advanced-settings/focus/Live View paths on R6 Mark III, then add only further vendor settings or Touch AF commands backed by reliable evidence.
- Validate the implemented PC CCAPI, Android-to-Desktop-Bridge, persistent gphoto2 USB preview, and USB PC control paths on R6 Mark III, then retain Canon EDSDK as an optional user-installed adapter.
- Validate the implemented iOS SwiftUI CCAPI app, including RTP when advertised and Wi-Fi/cellular coexistence, on an iPhone and R6 Mark III; keep iOS USB/PTP as a research track.

## Physical-Camera Evidence

Android, iOS, and PC can create an in-app physical confirmation record for the current connection, and their diagnostic reports can be checked with the repository's strict R6 Mark III verifier. It rejects stale, inconsistent, truncated, or privacy-unsafe reports; required capabilities pass only when they were both advertised and observed successfully in the current session. Physical camera-side results remain a separate explicit operator confirmation. See [Device Validation](docs/device-validation.md) for the workflow and auditable Markdown/JSON output.

See [docs/feature-status.md](docs/feature-status.md) for the canonical completeness ledger, plus [docs/architecture.md](docs/architecture.md), [docs/control-transports.md](docs/control-transports.md), [docs/android-usb-ptp.md](docs/android-usb-ptp.md), [docs/desktop-bridge-protocol.md](docs/desktop-bridge-protocol.md), [docs/ios-ccapi.md](docs/ios-ccapi.md), [docs/device-validation.md](docs/device-validation.md), and [docs/reference-projects.md](docs/reference-projects.md).

## License

Open EOS Control is licensed under the [Apache License 2.0](LICENSE).

Open EOS Control is not affiliated with or endorsed by Canon. Canon and EOS are trademarks of their respective owners.
