# Camera support and compatibility summaries

[繁體中文](compatibility-reports.zh-TW.md) | [Photography workflow](photography-workflow.md)

Connecting does not prove that remote shooting is available. [#256](https://github.com/js051/open-eos-control/issues/256) is a USB example. Asking for help does not require a public post, an image or a full debug report.

## Where to start on Android

Open **Support and privacy** before connecting, or **Photography tools → Open EOS Control support**. Connection errors and Debug also offer **Report a camera issue**. Help remains available when workshop integration is off. Camera control requires no account.

- [Private support](https://guzzzi.com/en/contact?from=software%3Aopen-eos-control&intent=support) or [support@guzzzi.com](mailto:support@guzzzi.com). Private web messages may require a verified email. Direct email needs no website account.
- [Public Android feedback](https://guzzzi.com/feedback?product=open-eos-control&platform=android) opens the Chinese directory. Publishing a problem or suggestion is a separate decision. Do not post private details. Report community abuse at its source.
- [Privacy policy](https://guzzzi.com/en/privacy/open-eos-control) and [Guzzzi account deletion](https://guzzzi.com/en/privacy#account-deletion). Deleting a web account, clearing local history and deleting camera files are different operations.

Links contain only fixed routing fields. No account, message, photo, EXIF, credential or summary enters a URL. If a browser is unavailable, the address and support email are selectable. The GitHub link opens the issue index, not a prefilled draft. Opening a page or chooser is not proof of submission.

## Optional technical summary

Choose a topic and review the details before sharing text through the system chooser. Changing the topic hides the share action until reviewed again. The values are fixed when opening the page; reopen for a new session. Cancelling does not copy, upload, reconnect or control the camera.

The summary is built from allowlisted data, not a redacted dump. Unknown values are omitted. Distinguish app support from session observations, physical validation and user-reported symptoms. For USB, keep the reported vendor extension, gate status and only relevant advertised operations. Exclude arbitrary model suffixes, serials, network addresses, credentials, file names, payloads, free-form errors and images. Screenshots are not attached.

### Summary and receiver rules

The [JSON Schema](../contracts/compatibility-report/v1/summary.schema.json) and [synthetic examples](../contracts/compatibility-report/v1/examples.json) define `open-eos.compatibility/1`. It is a technical summary, not consent, a case or a compatibility certificate. Never parse the share title as evidence.

| Context | Evidence |
| --- | --- |
| All | `platform`, `session`, `feature` and a recognized `appVersion` if available. Exclude previews and simulators from physical counts. |
| Connection failure | Only the disconnected connection topic can include the current `attempt` and `failure` codes; desktop bridge attempts also carry `cameraViaBridge`. Do not guess a model. |
| Connected | When available: `model`, `deviceVersion` (preserve numeric prefixes; do not infer firmware), `transport`, `offered` (app capability) and `observed` (session evidence). |
| USB | Preserve the wire `extension`. The `remoteGate` distinguishes unrecognized, missing operations, preparation unconfirmed and prepared. Only allowlisted `operations` are included. If `truncated`, upstream evidence may be incomplete. Absence does not establish lack of support. |

Validate each example's `summary` against the schema and compare to `valid`. Reject unknown versions, extra fields, duplicate keys, oversized data and cross-session fields without storing rejected input. The examples make no device claims.

## Acceptance boundaries

- App: check localized fixed links, browser fallback, offline preview, topic changes, cancellation, and that disconnects cannot report a previous camera. Compare shared text with the preview. No URI or file grants.
- Site: separately verify product, platform and category through sign-in and form creation, private messages and explicit publication. The app does not maintain a second account system, submission queue or case tracker.
- Camera: verify USB identification, Live View, stop and return to body control on hardware. Never infer model support from one extension ID, a simulator or CI.
