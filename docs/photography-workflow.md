# Development plan: capture, edit and shoot with a reference

[繁體中文](photography-workflow.zh-TW.md) · [Feature status](feature-status.md) · [Camera Import V1](../contracts/camera-import/v1/README.md)

**First goal: edit the photo just taken on Android and get back to the next shot.** Start with an EOS R6 Mark III, direct CCAPI and one JPEG. USB, other models, RAW, PC and iOS each need separate evidence.

This is a plan, not a list of shipped features. Reviewing and saving the original is a complete workflow on its own. Verify that path before adding three optional integrations: Serein handoff, Guzzzi links and shooting with a reference. Here "plugin" means an independently optional feature, not a mechanism to download or execute third-party code.

## Responsibilities

| User choice | Open EOS Control owns | What to reuse |
| --- | --- | --- |
| Shoot, select and save | Camera session and capabilities, viewfinder and focus, recent shots, transfer, verification and recovery | No account, Internet access or companion app required |
| Edit in Serein | Share only selected originals, check each receipt and preserve the return position | The receiver owns the library, exact deduplication, RAW/JPEG editing, drafts, versions and export |
| Explore, try a look or discuss | Open a specific work, recipe version or support page in context | Serein and Guzzzi are two ways into one community. Keep the original work, author and interactions together. Do not build another feed or identity system in the camera app |
| Shoot with a reference | Bring an authorized reference into the viewfinder and compare it with available camera settings | The source supplies the permitted reference and attribution; the editor renders the recipe |

**Public builds are mandatory.** A clean public checkout and documented public tools and dependencies must suffice for a normal debug build and required tests. Do not require private Git access, internal packages, project signing keys, a member account or a live service. Shared code needs publicly obtainable, pinned artifacts with compatible licensing. Otherwise integrate through versioned public contracts or optional services. Do not depend on undocumented interfaces or show actions with no working destination.

## Delivery order

**First implementation PR:** Reuse the [receiver tests](../android/app/src/androidTest/java/dev/openeos/control/ui/SavedJpegReceiverInstrumentedTest.kt) and [handoff implementation](../android/app/src/main/java/dev/openeos/control/ui/CameraImportHandoff.kt) for the single-photo path in steps 1 and 2. Select saved photo A in the normal UI, disconnect the camera, then test both success and cancellation. Both must return to A with zero further original requests to the camera. Only a valid import receipt can show an import. Reproduce gaps before changing code; do not introduce a second transfer queue.

### 1. Standalone: review and save immediately

- **Start with one shot.** With only camera Wi-Fi, no Internet and no receiver installed, shoot, open the recent photo, zoom to check focus, save and return to shooting. The first preview must not wait for a full-card scan or fetch a batch of originals. If several new files could belong to the capture, let the user choose. Newest does not prove correlation.
- **Verify the source before handoff.** Reject empty files, short reads, partial responses to whole-file requests and mismatches against known lengths or trusted digests. Test valid player range requests separately. A matching receiver digest confirms agreement between copies, not completeness at the camera.
- **Acceptance:** On a large mixed photo/video card, record shutter-to-first-recognizable-preview time, listing requests and original reads. Compare the saved bytes with a controlled original. A disconnect, cancellation or storage failure must leave no visible partial file. Allow retry from the same item without firing the shutter again.

### 2. Serein handoff: edit the same photo and return

- Reuse [camera selection and saved JPEGs from this session](validation/android-saved-jpeg-handoff-2026-10-07.zh-TW.md). First verify one saved JPEG after disconnect: recheck the local original without fetching it from the camera again. Open that photo in the receiver without overwriting an existing draft on duplicate import. Cancel or return to the same selection. Local save must work if the receiver is absent or access is denied.
- Next, test multiple selections. Distinguish downloadable, importable and editable before transfer. Check receiver support, known sizes, staging space and batch limits. Explain uncertainty and offer a single item or local save. A protocol ceiling is not a receiver capacity. Confirm proposed splits, never truncate silently or split confirmed RAW+JPEG pairs to fill a batch. Never pair by filename alone across slots, card changes or missing timestamps.
- Use short-lived read-only grants and verify the exact V1 session and item set. Distinguish imported, exact duplicate, cancelled, failed and unconfirmed outcomes. Receipts prove neither editing nor publication and never grant deletion rights. Report cleanup separately. Capability negotiation and recipe references need separately versioned public definitions and compatibility tests, not extra fields in strict V1.
- **Acceptance:** With a test receiver advertising a limit of N, exercise N and N+1, mixed formats, low space, same-length replacements, process interruption and invalid receipts. Retry only confirmed failures. Reconcile uncertain outcomes before replay. Never resend successes or change originals on either device.

### 3. Guzzzi links: from edit to original work and product services

- [Support and privacy](compatibility-reports.md): open private help or public feedback without sending a draft. A reviewed technical summary can be shared separately. Support remains available when workshop integration is off.

- **Android share targets:** Share a single compatible JSON recipe from the editor to Open EOS Control and confirm its version for this session. A shared file is not a public work or permission to publish. Share a canonical work or reply link separately to review its origin. Both targets can be disabled independently. See the [Android walkthrough and evidence](validation/android-photography-tools.zh-TW.md).
- **Feed links and revisions:** Keep the original post and reply. Only offer a reference after an explicit lookup confirms the matching public Workshop post. Publication revision is independent of file schema. Comparing another local or public recipe must retain the current selection and its import result until confirmation.
- Try a specific recipe version on the user's photo in the editor. Cancel restores the draft; only confirmation changes the edit. Saving an edit, favoriting a post, saving a recipe version and publishing are separate decisions. Confirm the output, recipe, equipment details and audience individually. Never preselect originals, drafts, GPS or device identifiers for publication.
- Start with verifiable public links to original works and product help. Add feedback, voting, status and version notifications only where supported. Diagnostics require separate preview and consent. Prompt for sign-in only for member actions. Never pass sign-in credentials between apps.
- **Acceptance:** Both entry points reach the same work and discussion. A new author release must not substitute a different recipe version. Withdrawal, offline use, cancelled sign-in and broken links must not redirect to another work, change local photos or prevent shooting.

### 4. Shoot with a reference: from a work back to the viewfinder

1. **Start locally.** Let the user choose their own photo first, then support works authorized by their authors. Include only permitted previews, attribution and optional capture details. When preview rights are missing, link to the original without storing or overlaying it.
2. **Compare, do not apply automatically.** Offer a dismissible overlay with adjustable opacity or a side-by-side view. Keep focus, shutter and exit accessible. Separate reference settings from actual camera values. Explain missing focal lengths, incompatible lenses and read-only modes. External content must never trigger a write, shutter or recording.
3. **Keep the next step optional.** Return the new shot to step 2 to try the chosen recipe version in the editor. Compatible [LUTs](lut-preview.md) are for monitoring only. Do not bake them into originals or promise a match with RAW development.

**Acceptance:** Local references work offline. Tap focus must still map to the actual viewfinder after rotation, scaling and cropping. Recheck capabilities after switching cameras. Closing a reference restores the prior view. Loading or switching references must never send a capture command.

## What counts as done

| Scope | Minimum evidence | Does not prove |
| --- | --- | --- |
| Public build and regression | Clean debug build without private credentials; [contract fixtures](../contracts/camera-import/v1/fixtures/), simulator and [test receiver](../android/app/src/androidTest/java/dev/openeos/control/handoff/) cover success and failure | Actual receiver or camera behavior |
| Two installed apps | Both builds, length and digest comparison for the same original, return position, cancellation, restart and draft preservation. Verify work and version separately using isolated community data | Physical capture, every format or a production service |
| Physical devices | Follow [device validation](device-validation.md). Identify camera model, firmware, transport, app builds, observed actions and limits. Reopen the original at its actual destination | Other models, platforms or transports |

**End-to-end acceptance:** Shoot A, save and hand off A, try a look, choose to share, open the authorized reference from the same work, shoot B and try the original recipe version. Check that B did not overwrite A or its draft. Repeat with sharing declined and all integrations disabled: shooting and saving B must still work.

Deliver one reproducible user outcome per PR and distinguish passed, failed and untested cases. Publish only sanitized summaries and synthetic examples, not original photos, private links or raw diagnostics. Cross-app acceptance and [release decisions](development-workflow.md) are separate. Neither a plan nor one passing test changes feature status.
