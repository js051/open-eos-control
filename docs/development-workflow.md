# Development And Release Workflow

[繁體中文](#繁體中文) | [English](#english)

## 繁體中文

這套流程把「寫完程式」、「通過對應驗證」、「進入 main」與「真的發布」分成機器可判定的狀態。PR 會依變更路徑執行相關平台矩陣；workflow 改變時跑完整矩陣，版本 PR 仍依實際變更路徑分類。相同 Git tree 不會在 `main` 與 tag 再各跑一次。

### 狀態定義

| 狀態 | 唯一判定依據 | 不代表 |
| --- | --- | --- |
| Implemented | worktree 內已有實作與對應測試 | PR 已可合併 |
| PR ready | exact PR head 的 `ci-complete` 成功 | 已進入 `main` |
| Main accepted | `Main acceptance / main-accepted` 已驗證 squash merge 與成功 PR 的 tree；只有版本變更 merge 另產生 `release-candidate-<commit>` | 已建立 Release |
| Preview released | `Release development preview / release-published` 成功，且 GitHub prerelease 資產存在 | 已完成實體相機驗證或已達穩定版 |

模擬器、mock server、HTTP fixture、AVD 與 iPhone Simulator 都屬於可重現自動驗證，不能取代實體 EOS 相機／手機／USB 路徑的驗證紀錄。

### 收斂到 dev

- 先比對來源分支、已合併 PR 與目前行為。已由後續修正涵蓋的舊分支保留歷史，不整批重送；只移植有明確缺口的差異。
- 在同一張 PR 留下受驗 head、合併提交與剩餘限制。若 squash 後的 tree 不同，先核對 base 前進的檔案及交互影響，再決定需補的驗證。查看實際觸發的 dev 檢查；沒有該路徑的 job 不算通過或失敗，不手動複製矩陣。
- 已進 dev 不等於已進 main、可下載或完成真機驗收。[Android 首次封測](android-play-readiness.zh-TW.md)另看實際安裝來源與版本。外部裝置、帳號或服務尚未就緒時，記下待驗操作，先做其餘可交付項目。

### Android 驗證入口與補充診斷

- **正式 Android 單元驗證只有標準 Gradle 入口**：在 `android/` 執行 `./gradlew :app:testDebugUnitTest`；完整 app／APK 另走原本 `assembleDebug` 與 CI。手動 Kotlin 編譯、抽取方法或 scoped JUnit 全綠不能代替它。
- `android/gradle/unit-test-runtime.properties` 只規範測試 Java 17、assertions 與 coroutine debug／stacktrace recovery，不改 production app、不複製完整 dependency catalog。Gradle 原 Test task 和四個已遷移的補充入口讀同一份 profile。
- 已遷移入口是 `scripts/validation/run-android-still-transport-host.py`、`scripts/validation/run_android_focus_ack_host.py`、`scripts/validation/run-android-direct-release-transport-host.py` 與 `scripts/validation/run-android-liveview-transport-host.py`。四者的 Java 選擇、receipt 校驗、compiler／test runtime classpath 和 flags 改由 `android_host_runtime.py` 管理；原 extracted fixture／失敗標記不變。它們仍是合成 transport 診斷，不是真 Android、OkHttp socket 或裝置驗收。
- 補充執行需要明確已安裝的 `--java`、`--jars` 與既有 checksum receipt（必要時指定 `--tool-receipt`）；缺件、版本或 hash 不符就停止，不自動下載或改用其他 Java。compiler 自身的 coroutine 1.8 與 product runtime 的 1.9 保持分開。
- Gradle 產生 `app/build/tmp/testDebugUnitTest/runtime-contract.json`，記錄實際 launcher、resolved artifact hashes 與測試 profile。原 JUnit XML/stdout 以 `OEC_GRADLE_RUNTIME_MANIFEST` 保留可取回的完整閉合 manifest，毋須新增 CI upload。標準 JUnit 的 `OEC_UNIT_RUNTIME` stdout 另核對實際載入的 Kotlin／coroutines／JUnit jar 身分，欄位不包含絕對路徑、使用者素材或憑證。
- 補充入口的 `--gradle-manifest` 只能比較**真正執行過的 Gradle manifest**。沒有時明列 `GRADLE_COMPARISON_NOT_RUN`；selected jar hashes 相同也不是完整 AGP、Android resource 或 app build 等價。本機缺正式 Gradle／SDK 時保留正式驗證 NOT_RUN，不得自製一份 manifest 充數。
- Gradle 可能重複列出同一 resolved artifact；consumer 只將 coordinate／file／SHA256 全同且完整的重複紀錄視為同一身分，不改 manifest 原文。同名但 coordinate 或 hash 不同、必要 selected artifact 缺失仍停止。
- 2026-10-25 producer-schema 驗證收緊：傳入 Python formal-manifest comparator 的**每筆** artifact（包含 singleton 與非 selected row）須有真正非空、無 ISO control 字元的 coordinate／file／SHA256 字串；file 為不含路徑或 drive 語法的 basename，SHA256 為 64 位小寫 hex。coordinate 是身分標籤，不另強制 GAV grammar；完整的非 jar artifact 仍可存在。annotations 仍可缺席且不比對 selected hash，但若出現也須符合 row schema。舊版僅在 duplicate 分支檢查完整性，因此這是語義收緊，不是行為不變的重構。過往手工精簡或缺欄位的 receipt 會被拒絕；保留舊證據，重新取得真正 Gradle 產生的完整 manifest，不可回填猜測欄位。supplemental receipt 的 coordinate-free 模式與未提供正式 manifest 時的 `GRADLE_COMPARISON_NOT_RUN` 不變。
- Direct-release 與 LiveView 仍以原 Git baseline／current source 執行原情境，保留全部來源 guard；缺少原 object 必須停止，不以合成 commit、改寫 baseline 或跳過 assertion 補齊。比較舊／共用 launcher 時，具名 baseline assertion RED 與 current PASS 分開記錄；原歷史 receipts 不改寫。共用入口的 assertions／coroutine recovery 是刻意對齊正式測試設定的行為差異，不宣稱遷移只是文字重排。
- 其餘歷史 extracted runners 尚未遷移，不能聲稱全部入口已統一。保留它們與歷史 receipts，但新工作不得再複製 flags／classpath 配方；優先以正式 source-set tests 取代已重複的 active 診斷。

本次有限重構與實際驗證狀態見 [runtime／preview owner 記錄](validation/android-runtime-and-preview-owner-2026-10-22.zh-TW.md)。

### 發布通道

- 目前唯一啟用的發布通道是 **Development Preview**。GitHub 上既有版本與目前 workflow 都是 prerelease；版本號升為 patch 或 minor 仍然只是下一個 Preview，不代表穩定版。
- Preview 可以在部分真機驗證仍待完成時發布，前提是預定測試範圍沒有未解 P0/P1、限制與證據寫得準確，且不宣稱尚未證實的相機／傳輸相容性。缺少真機證據限制的是宣稱，不會單獨否決 Preview。
- Stable 目前沒有啟用的門檻或發布路徑。不得沿用 Preview workflow 後移除 prerelease 標記，也不得因版本號、完成度觀感或 CI 綠燈稱為 Stable。未來要開啟 Stable，必須由維護者另行核准驗收範圍、實體裝置矩陣、簽章與升級政策，並以獨立變更落實。

### 決策原則

產品優先順序由維護者決定，技術狀態則由可重現證據決定。對話中的「要進版了嗎」、「不用發版嗎」或預期答案，只會觸發重新稽核，不會直接改變結論。重新稽核必須先確認最新 tag、相對變更、未解決問題、exact-SHA CI、`main-accepted`、候選資產與實體裝置證據，再提出建議。

如果新證據改變結論，應明確說出改變的是哪一項證據。如果證據沒有改變，不應為了附和最新一句話而反轉建議。維護者可以要求暫停、改變產品優先順序，或要求立即取得一個已準備好的 build；但不能以對話略過失敗測試、缺少資產、版本不一致、未驗證的實機宣稱或下列發版門檻。

### 進入 Main 與發版判定

合併與發版是兩個獨立決定：

| 決定 | 應執行的時機 | 不足以單獨成立的理由 |
| --- | --- | --- |
| 合併至 `main` | PR 範圍完整、non-goals 清楚、對應測試存在、沒有該範圍的 P0/P1 blocker，且 exact head 的 `ci-complete` 成功 | 程式已寫完、focused test 單獨通過、使用者期待已完成 |
| 不發版 (`none`) | 只有文件、測試、CI、內部重構或維護，且沒有使用者需要立即取得的安裝／安全／發版修復 | `main` 有新 commit、CI 綠燈、距離上次發版有一段時間 |
| Patch | 修正既有功能、效能、安全、安裝或封裝，且保持向後相容 | 修改檔案很多、問題看起來重要 |
| Minor | 形成一組可說明、可下載測試的新使用者功能；`1.0.0` 前不相容的產品或協定契約變更也至少升 minor | 單一內部 API、新增未接 backend 的 UI、只有 simulator 假功能 |
| Major | `1.0.0` 後有明確不相容的公開契約或使用流程變更 | 視覺改版、一般重構 |

每個 PR 必須在 `Release Assessment` 記錄：最新 release baseline、建議影響等級、使用者／測試者可獲得的價值、未解 blocker 與實體裝置狀態。問句不是 release approval；即使維護者明確要求立即發版，也要先完成這份稽核。門檻全部通過時不需要等待固定日曆；門檻未通過時則應修正或明確 hold，不得先 tag 再補證據。

發版前至少必須同時成立：

- 自最新 tag 起有值得散布的使用者或測試者價值，或有必須立即送達的安全／安裝／發版完整性修復。
- 發版變更範圍沒有未解 P0/P1；其他 roadmap 缺口可以存在，但 release notes 必須準確列為限制，不能宣稱完成。
- 版本依上述規則分類，所有程式、README、CHANGELOG 與 release notes 完全一致。
- 版本 PR exact head 的 `ci-complete` 成功，squash merge 後 exact main commit 的 `main-accepted` 成功。
- immutable candidate 的預期資產與 checksum 齊全。涉及真機相容性的宣稱另需對應 device evidence；沒有實機證據時必須維持「自動驗證／待實機驗證」措辭。

### PR 階段

- `.github/workflows/android.yml` 只由 pull request 觸發。
- 同一 PR 推入新 commit 時，舊 run 會取消，避免同時測試已過時的 SHA。
- `dorny/paths-filter` 以固定 commit SHA 執行變更分類。所有 PR 都跑秘密掃描、版本一致性、device-evidence／CI／release helper 測試與 actionlint；只有受影響的平台才啟動 Android unit/UI API 34/UI API 36、Camera Import contract、Simulator、Desktop Bridge、Windows standalone、Swift Core 或 iOS App/UI。
- Repo 的 GitHub Actions allowlist 必須包含相同的 `dorny/paths-filter@<commit>`；更新 workflow 中的 SHA 時要在同一項工作同步更新 allowlist，且不得改成 owner-wide 萬用規則。
- `simulator/**` 會同步觸發依賴 fake camera 的 Android、PC 與 iOS 整合測試；`.github/workflows/**` 會觸發完整矩陣，避免 workflow 自己未被驗證。
- 版本 PR 的標準版本檔會觸發 Android unit/UI API 34/UI API 36、Camera Import contract、Simulator、Desktop Bridge、Windows standalone 與 iOS App/UI；獨立 `ios-core` job 只有 `ios/OpenEOSCore/**` 或 `.github/workflows/**` 改動才啟動，不能把版本 PR 統稱完整矩陣。Desktop Bridge wheel/source distribution、Windows executable、Camera Import schema ZIP 與 Kotlin JAR 由對應驗證步驟／job 建立，保存為該 run 的 immutable candidate artifacts。
- `ci-complete` 是唯一 GitHub required check。它逐項驗證受影響 job 必須成功、未受影響 job 必須是 `skipped`；只有它成功才能稱為 PR ready。

### Android 依賴快取

- `main` 是預設分支。`Android host dev validation` 明確允許 `push` 到 `dev` 時由 `setup-gradle` 寫入該分支的快取；以 `dev` 為基底的 PR 使用預設唯讀模式。不要同時啟用 `setup-java` 的 Gradle 快取或另存整個家目錄。
- Host 沿用單元測試與 APK 建置，另檢查 Android Test AAR metadata 以預熱 UI 相依套件，不啟動模擬器。Robolectric 自行下載的 Android 執行檔在 Actions 改存 Gradle User Home 的 `caches/robolectric`，不快取整個 `~/.m2`。
- 外掛和一般依賴都保留 `google()`。Actions 優先使用 [Google 的 Maven Central 鏡像](https://docs.cloud.google.com/docs/buildpacks/java)，本機優先使用 Central；找不到模組時再查另一端。Gradle 會跟隨 [metadata 的來源](https://docs.gradle.org/current/userguide/declaring_repositories_basics.html) 下載檔案，已選定來源後的 JAR 失敗不保證切換。Robolectric 的獨立下載器在 Actions 只使用鏡像。
- 查核時先看 `dev` 的 `Post Set up Gradle` 存檔紀錄，再看下一次 PR 的 `Set up Gradle` 還原紀錄。首次建置、快取被回收或依賴更新仍可能連網；不強制 `--offline`，也不自動重跑測試。

### Main 接受階段

- `.github/workflows/main.yml` 不重跑完整矩陣。
- provenance verifier 透過 GitHub API 找出 squash merge 所屬 PR，fetch 該 PR head，並比較兩者 Git tree SHA。
- verifier 接著要求 exact PR head 最新的 `CI` workflow run 已完成且成功；不同 tree、失敗 run、進行中 run 或 direct push 都會拒絕。
- workflow 以 TOML parser 比較 merge 前後的產品版本。一般 feature、fix、docs 或 maintenance merge 在 provenance 通過後即完成，不建置或保存無法發版的重複候選包。
- 只有版本確實改變時，workflow 才從成功 PR run 下載 immutable Bridge／Windows／Camera Import candidates，另建置需要 repository secrets 的固定簽章 Android APK。
- 版本 merge 的六個產品資產（APK、Windows executable、wheel、source archive、Camera Import schema ZIP 與 Kotlin JAR）名稱、大小與 SHA-256 會寫入 `BUILD-PROVENANCE.json`，再一起上傳為 `release-candidate-<main commit>`。Camera Import 兩個資產使用 `contracts/camera-import/v1/VERSION` 的獨立契約版本，完整名稱以 `scripts/release/release_candidate.py` 為準。

### 發版階段

1. 在獨立 PR 同步 Android、iOS、Bridge、Simulator、README、繁中 README、CHANGELOG 與 release notes 的版本。
2. 執行 `python scripts/release/verify-version.py --tag vX.Y.Z`。此命令會拒絕程式與文件版本落差。
3. 等待 `ci-complete`，squash merge，接著等待 exact main commit 的 `main-accepted`。
4. 只在該 accepted commit 建立 annotated `vX.Y.Z` tag。
5. Release workflow 驗證 tag、main ancestry 與 successful main run，下載 exact commit candidate，再次核對 provenance hashes 後發布。
6. 只有 `release-published` 成功且 GitHub prerelease 顯示上述六個產品資產、`BUILD-PROVENANCE.json` 與 `SHA256SUMS.txt` 時，才回報 Preview released。

Candidate artifacts 保留 14 天，因此版本 PR 合併後應在此期限內建立 tag。失敗或過期時必須重新經過 PR／main promotion，不可手動替換 Release 檔案。

### 避免重工

- 在 `dev`，只改 Android 一般版 App 的宿主驗收／建置腳本與其單元測試時，由 Linux 執行敏感資訊掃描、workflow 語法、單元測試及 Ruff；不啟動 Apple 或桌面建置。共用驗證程式或產品程式也有變動時，照原路徑執行對應檢查。宿主測試不是 Android 裝置驗收，這項分流不改變 PR、`main` 或發版門檻。
- 開始前先看 `git worktree list`、現有 branches、PR 與 Actions runs，避免為同一目標再開一份工作。
- CI 顯示 queued 或正常進行時只追蹤狀態；先定位具體失敗 step 才重跑。
- 每個 PR 在模板列出 Evidence、Validation、Device Status 與 Non-Goals，未完成的相鄰能力留給後續 PR。
- 使用現有 Gradle、SwiftPM、pytest、npm、GitHub Actions artifacts 與小型 Python verifier；不維護另一套平行建置系統。
- GitHub `main` ruleset 只要求 `ci-complete`，不直接要求可能被路徑分類刻意 skip 的平台 job。Repo 僅允許 squash merge，合併後自動刪除遠端分支；若設定與本文件漂移，應先修正設定再宣稱流程生效。

## English

This workflow gives machine-verifiable meanings to implemented, appropriately validated, accepted on `main`, and actually released. Pull requests run the platform matrix selected by changed paths; workflow changes run the complete matrix, while version PRs still use actual changed-path classification. The same Git tree is promoted instead of retested on both `main` and a tag.

### State Model

| State | Authoritative evidence | Does not mean |
| --- | --- | --- |
| Implemented | The worktree contains the implementation and focused tests | The PR is mergeable |
| PR ready | `ci-complete` succeeded for the exact PR head | The change is on `main` |
| Main accepted | `Main acceptance / main-accepted` verified the squash-merged tree against its successful PR; only version-changing merges also produce `release-candidate-<commit>` | A GitHub Release exists |
| Preview released | `Release development preview / release-published` succeeded and GitHub prerelease assets exist | Physical-camera validation is complete or the product is stable |

Simulator, mock-server, HTTP-fixture, AVD, and iPhone Simulator results are deterministic automated evidence. They never replace a recorded physical EOS camera, phone, or USB validation.

### Integrating into dev

Compare old branches with merged PRs and current behavior before porting a gap. Keep the tested head, squash commit and remaining limitations on the PR. If the trees differ, inspect intervening base changes and their interaction before choosing additional checks. Inspect the dev jobs actually triggered; do not duplicate the matrix or count absent jobs as passes. Integration is not main acceptance, publication or device evidence. Track the [first Android closed test](android-play-readiness.md) by installed version and source. Record unavailable external checks once and proceed with independent work.

### Android verification entrypoints

The formal unit gate remains `./gradlew :app:testDebugUnitTest` from `android/`, followed by the original app/APK checks. Scoped manual compilation is supplemental, never a replacement. The small `android/gradle/unit-test-runtime.properties` profile controls Java 17, assertions and coroutine recovery only for tests, not the application.

The existing still-transport, focus-ACK, direct-release-transport and liveview-transport diagnostic scripts share `scripts/validation/android_host_runtime.py`; their duplicate verification/classpath/Java launch configuration is removed, while their original extracted fixtures remain. They require existing receipt-pinned tools and do not install or download anything. Compiler and test-runtime dependencies remain separate.

Direct-release and LiveView retain their original Git baselines, current-source guards and scenarios. A missing historical object must stop the diagnostic, not be replaced with a synthetic commit, rewritten baseline or skipped assertion. Compare original and shared launchers with named expected baseline assertion failures recorded separately from current passes; never rewrite historical receipts. Explicit assertions and coroutine recovery intentionally align test semantics, so this migration is not merely a textual rearrangement.

The ordinary Gradle Test task writes `app/build/tmp/testDebugUnitTest/runtime-contract.json`. The existing JUnit XML/stdout retains it as `OEC_GRADLE_RUNTIME_MANIFEST`, without a new upload route. The standard JUnit source-set contract verifies loaded Kotlin, coroutine and JUnit origins and emits closed-field `OEC_UNIT_RUNTIME` metadata without private paths. A supplemental run without an actual Gradle manifest reports `GRADLE_COMPARISON_NOT_RUN`; matching selected jar hashes still does not establish full app/AGP/resource equivalence. Other historical runners are not yet migrated and remain explicitly supplemental. Do not add another copied launch recipe or rewrite historical evidence.

Gradle may list the same resolved artifact more than once. The consumer accepts only complete, identical coordinate/file/SHA256 duplicates without rewriting the manifest. Conflicting identities under one filename and missing selected artifacts still fail closed.

The 2026-10-25 producer-schema hardening checks **every** row passed to the Python formal-manifest comparator, including singletons and unselected artifacts: coordinate/file/SHA256 must be actual nonblank, ISO-control-free strings; file must be a flat basename without directory or drive syntax; SHA256 must be 64 lowercase hex characters. Coordinates remain identity labels, without a new GAV grammar, and valid non-jar artifacts remain supported. Annotations retain their selected-hash exemption and may be absent, but present rows must be well-formed. This deliberately tightens the old duplicate-only completeness check. Older hand-trimmed or incomplete receipts are rejected: preserve them and obtain the complete manifest from a real Gradle invocation rather than inventing missing fields. Coordinate-free supplemental receipts and `GRADLE_COMPARISON_NOT_RUN` without a formal manifest are unchanged.

### Release Channels

- **Development Preview** is the only active distribution channel. Existing GitHub versions and the current workflow are prereleases; choosing a patch or minor version still creates the next Preview and does not promote the product to stable.
- A Preview may be published while some physical-device validation remains pending when the intended test scope has no unresolved P0/P1 issue, limitations and evidence are accurate, and no unverified camera or transport compatibility is claimed. Missing physical evidence limits claims; it is not by itself a Preview blocker.
- Stable has no active acceptance criteria or publication path. Do not reuse the Preview workflow without the prerelease flag, and do not infer stability from a version number, perceived completeness, or green CI. Enabling Stable requires separately maintainer-approved device coverage, signing and upgrade policy, acceptance criteria, and automation changes.

### Decision Integrity

The maintainer controls product priority; reproducible evidence controls technical status. Conversational prompts such as "should this be versioned now?" or "why not release?" trigger a fresh audit rather than supplying the conclusion. That audit checks the latest tag, release delta, unresolved findings, exact-SHA CI, `main-accepted`, candidate assets, and physical-device evidence before recommending an action.

If new evidence changes the recommendation, identify the evidence that changed. If the evidence did not change, do not reverse the recommendation merely to mirror the latest wording. The maintainer may pause work, redirect product priority, or request an immediately available ready build. Conversation cannot waive failed tests, missing assets, version drift, unsupported physical-device claims, or the release gates below.

### Main And Release Decisions

Merging and publishing are independent decisions:

| Decision | Use it when | Not sufficient by itself |
| --- | --- | --- |
| Merge to `main` | The PR scope is complete, non-goals are explicit, relevant tests exist, no in-scope P0/P1 remains, and `ci-complete` passed for the exact head | Code was written, one focused test passed, or completion is expected |
| No release (`none`) | The delta is documentation, tests, CI, internal refactoring, or maintenance with no installation, security, or release-integrity fix users need immediately | `main` has a new commit, CI is green, or time passed |
| Patch | Backward-compatible correction to existing behavior, performance, security, packaging, or installation | Many files changed or the issue feels important |
| Minor | A coherent new user-visible capability is ready for distribution; before `1.0.0`, incompatible product or protocol-contract changes also require at least a minor bump | An internal API changed, a UI is disconnected from its backend, or only a simulator implements it |
| Major | After `1.0.0`, a public contract or workflow changes incompatibly | A visual redesign or ordinary refactor |

Every PR records a `Release Assessment`: latest release baseline, proposed impact, user/tester value, unresolved blockers, and physical-device status. A question is not release approval. Even an explicit request to release now first runs this audit. When every gate passes, no arbitrary calendar delay is required; when a gate fails, fix it or explicitly hold the release instead of tagging first and adding evidence later.

A release requires all of the following:

- The delta since the latest tag has distributable user/tester value, or an urgent security, installation, or release-integrity fix.
- No unresolved P0/P1 exists in the release scope. Other roadmap gaps may remain only when release notes accurately preserve them as limitations.
- The version classification follows the table and every code, README, CHANGELOG, and release-note declaration agrees.
- `ci-complete` passed for the exact version-PR head and `main-accepted` passed for the exact squash-merged commit.
- The immutable candidate contains all expected assets and checksums. Claims about physical-camera compatibility additionally require matching device evidence; otherwise wording must remain automated-only and pending physical validation.

### Promotion Path

- On `dev`, changes confined to the Android ordinary-app host acceptance/build drivers and their unit tests run the Linux secret scan, workflow syntax check, unit tests and Ruff without an Apple or desktop build. Mixed changes still select the checks for the other affected paths. These host tests are not Android device acceptance; PR, `main` and release gates are unchanged.
- Every pull request runs security, version consistency, evidence/helper tests, and actionlint. A commit-pinned `dorny/paths-filter` selects only affected Android, Camera Import contract, iOS, Bridge, Windows, and Simulator jobs; simulator changes also run every fake-camera consumer, while workflow changes run the complete matrix. Standard version-file changes select Android unit/UI API 34/UI API 36, Camera Import contract, Simulator, Bridge, Windows and iOS App/UI. The separate `ios-core` job runs only for `ios/OpenEOSCore/**` or `.github/workflows/**` changes, so a version PR does not inherently run every job. New commits cancel stale runs. `ci-complete` is the only required check and verifies both required successes and intentional skips.
- The repository Actions allowlist must contain that exact `dorny/paths-filter@<commit>`. Any workflow pin update must update the allowlist in the same task and must not broaden it to an owner-wide wildcard.
- `Main acceptance` finds the merged PR through the GitHub API, fetches its head, compares Git tree SHAs, and requires the latest exact-head PR workflow to have succeeded. Non-version merges stop after this provenance check and do not generate disposable release bundles.
- When the declared product version changed, `Main acceptance` reuses the tested Bridge, Windows and Camera Import artifacts and builds only the stable-signed Android APK that needs repository secrets. It records the six product assets (APK, Windows executable, wheel, source archive, Camera Import schema ZIP and Kotlin JAR), their sizes and SHA-256 hashes in `BUILD-PROVENANCE.json`, then uploads `release-candidate-<main commit>`. The two Camera Import assets use the independent contract version in `contracts/camera-import/v1/VERSION`; `scripts/release/release_candidate.py` defines the exact expected names.
- A version tag must match all code and documentation declarations, point to an accepted `main` commit, and reuse that exact candidate. The release job verifies provenance hashes, adds `SHA256SUMS.txt`, and publishes the prerelease without rerunning the product test matrix.

### Release Checklist

1. Prepare the version in a dedicated PR, including both READMEs, CHANGELOG, and release notes.
2. Run `python scripts/release/verify-version.py --tag vX.Y.Z`.
3. Wait for `ci-complete`, squash merge, and wait for `main-accepted` on the resulting commit.
4. Create an annotated tag on that exact commit within the candidate's 14-day retention window.
5. Report the version as Preview released only after `release-published` succeeds and all six product assets, `BUILD-PROVENANCE.json` and `SHA256SUMS.txt` are visible on the GitHub prerelease.

Inspect existing worktrees, branches, PRs, and Actions runs before starting or rerunning work. Keep evidence, explicit non-goals, and physical-device status in every PR so follow-up exploration remains active without inflating the current completion claim.

The GitHub `main` ruleset requires only `ci-complete`, never individual platform jobs that path classification may intentionally skip. The repository permits squash merge only and automatically deletes merged remote branches. Treat drift between those GitHub settings and this document as a workflow defect to correct before claiming the process is active.
