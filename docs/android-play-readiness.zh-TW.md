# Android 首次封測計畫

[English](android-play-readiness.md) | 繁體中文

**先讓一位攝影者完成一件事：** 不登入、不安裝其他 App，也能連接相機、拍一張、看見剛拍的照片，將原檔存到自己選的位置並重新開啟。首輪走 Google Play Android 封閉測試。這是開發順序，不是已上架、已獲核准或穩定版的公告。

## 先分清楚版本

2027-01-01 UTC，Android 產品基準 [dev aff95bac](https://github.com/js051/open-eos-control/commit/aff95bac61057b91033fe27f4cd7c25c4ad302fd)：

- [公開可下載的 Development Preview](https://github.com/js051/open-eos-control/releases/tag/v0.12.0) 是 v0.12.0。[來源](../android/app/build.gradle.kts) 是 0.13.0（29），不是已發版本。一般測試 APK、GitHub 預覽 APK、Play 安裝包各有自己的驗收證據。
- 先收斂到 `dev`。由對應 PR、受驗提交及合併後差異判斷哪些變更已整合，不能拿舊分支名稱、關閉狀態或一次綠燈代替。之後若要推進 `main` 或 GitHub 預覽，仍走[既有流程](development-workflow.md)。
- Android 先行；桌面和 iOS 維持已有功能及受影響的回歸。本次不要求跨平台追平、正式商店上線、所有機身實測或完整社群。

### 目前的起點

- [#258](https://github.com/js051/open-eos-control/pull/258) 把 USB 辨識、[支援與相機技術摘要](compatibility-reports.zh-TW.md)及單張原檔另存帶入 dev。[PR CI](https://github.com/js051/open-eos-control/actions/runs/53188793361) 的 API 34、36 各執行 481 項，沒有跳過或失敗。這不是 5D Mark III 真機或網站送件結果。
- [#259](https://github.com/js051/open-eos-control/pull/259) 只修正外部驗收工具。普通 App 已能開啟系統選檔器，下載中也確實叫出了鍵盤；套用篩選後的原檔完整性仍待驗證。日期視窗的說明過長，先讓兩個日期欄與「套用」容易找到，再把時區規則等細節收進可展開說明。

## 第一包怎麼做

| 順序 | 要交付的結果 | 最小判定 |
| --- | --- | --- |
| 1. 安裝身分 | 維護者先確認 Play Console 的套件、最高已用版號及簽章策略 | 決定既有預覽使用者能否原地更新。若同 ID 但簽章不相容，先決定遷移或獨立測試 ID；不得聲稱可覆蓋安裝。 |
| 2. 可建置的候選 | 支援目標 API 的 Android 工具鏈，以及可核對的 release AAB | 乾淨公開來源可產生未簽章的 bundle；核對合併後 manifest、原生程式庫、安裝與更新。保留普通 APK 和既有發版線。 |
| 3. 獨立拍攝 | 首頁能找到連線、離線預覽、使用說明與求助；拍完立刻找到剛拍的那張 | 完成下方一趟拍攝。斷線或取消有可理解的結果；不能重送快門、誤刪檔案或把部分檔案算成功。 |
| 4. 支援與申報 | App 內可開啟產品隱私頁及私人支援，不必公開回報 | 核對實際資料流、網站、商店文案和問卷。對未準備好的可選功能縮小首包範圍，不另建帳號或客服系統。 |
| 5. 小群封測 | 有一個由 Play 安裝、可升級、能回報的版本 | 維護者核准後才上傳；記錄 Play 實際投放的版本、安裝來源、更新結果與未測範圍。收斂影響拍攝或保存的回饋，再決定下一批。 |

### 先解開包與裝置的差異

- 目前 `dev.openeos.control`、min 26、compile/target 35。**先處理 target 36**，同步調整 compile SDK 與相容的 AGP、Gradle 和 lint，保留 JDK 17；例如 [AGP 8.10 支援 API 36](https://developer.android.com/build/releases/agp-8-10-0-release-notes)，不必為此一次升完所有依賴。提交前再查 [Play 目標 API](https://support.google.com/googleplay/android-developer/answer/11926878?hl=zh-Hant)。
- 檢查 [Android 16 行為](https://developer.android.com/about/versions/16/behavior-changes-16)：系統列與返回、旋轉鎖定、平板可調視窗、軟鍵盤與選檔器。不要靠鎖定方向掩蓋控制項被遮住。target 36 不預先索取 Android 17 的區網權限；改到 37 時才處理[區域網路授權與拒絕](https://developer.android.com/privacy-and-security/local-network-permission)。
- 普通 debug APK 的 AndroidX 圖形程式庫已核對 ZIP 與 ELF 對齊（四個 ABI）；不推論 Play 結果。對將投放的 AAB 及產生的分割 APK 依 [16 KB 指南](https://developer.android.com/guide/practices/page-sizes)核對，再用一台對應環境安裝啟動。測試用 `.debug` 不是上架身分。
- [預覽簽章](../android/signing/README.md)不能代替 [Play App Signing 與上傳金鑰](https://developer.android.com/studio/publish/app-signing)的決策。公開 CI 不接觸正式私鑰。記錄來源提交、版本、套件、bundle 摘要及驗證結果；切換簽章時同步核對交接雙方信任的身分。不要先卸載使用者現有 App。

### 一趟拍攝就能回答的問題

1. 從未連線狀態開始。沒有相機時可以檢查離線操作；需要確認傳輸時使用公開模擬器，不能用離線預覽替代。讓審核者有不依賴私人帳號、內部主機或實體相機的可操作路徑，另列需要配件的功能。
2. 連線、開關 Live View、調整一個機身允許的值、對焦、按一次快門。檢查回到機身操作時是否仍占用取景或半按。相機 Wi-Fi 和行動網路並存時，相機流量走選定網路。
3. 最近拍攝先見新檔，不先讀完整張卡。核對照片和影片的順序、日期不明時的呈現、同名或換卡不誤配。從預覽另存原檔，再開啟指定的目的檔；按可用證據核對檔名、長度及完整內容。完成前不可把佇列或縮圖當成原檔。
4. 一次驗一個實際風險：例如[下載中用真鍵盤改日期](validation/android-ordinary-media-acceptance.zh-TW.md)，或接收端未安裝、使用者取消、連線中斷後返回。沒有新風險或失敗證據，不重跑已通過的整套旅程。
5. 有實機時優先補 EOS R6 Mark III 的 Wi-Fi 拍攝、保存與取景釋放。USB 另記；實測哪條才宣稱哪條。[真機證據](device-validation.zh-TW.md)缺少時先做能做的，商店文案不得將合成測試寫成型號保證。

### 支援、隱私與可選整合

| 用途 | 第一版入口與限制 |
| --- | --- |
| 私人求助 | [產品支援](https://guzzzi.com/contact?from=software%3Aopen-eos-control&intent=support)或 [support@guzzzi.com](mailto:support@guzzzi.com)。只開空白表單，不把信箱、草稿、照片、EXIF、裝置資訊、憑證或診斷塞進連結。不能開啟時仍顯示可用地址。 |
| 公開參與 | [Android 回饋](https://guzzzi.com/feedback?product=open-eos-control&platform=android)是公開清單，並非私人客服。使用者選擇公開後才填表；確認新表單與登入返回仍保留產品、平台和分類。不得自動送出或把違規檢舉當公開回報。 |
| 資料處理 | 在 App 內及商店連到[產品隱私頁](https://guzzzi.com/privacy/open-eos-control)。依候選實際行為核對相機與 Bridge 流量、HTTP 提醒、連線設定與系統備份、下載紀錄、原檔、分享授權、支援和可選網站讀取。清除紀錄不等於刪除照片。[平台帳號刪除](https://guzzzi.com/privacy#account-deletion)與不需帳號的相機控制分開。 |
| 交接與作品 | [Serein 交接與 Guzzzi 作品](photography-workflow.zh-TW.md)是可選項；只用公開契約，不能依賴私人倉庫。接收端只拿到明選素材，不因回執刪相機檔案。若首包含公開作品，按[使用者內容政策](https://support.google.com/googleplay/android-developer/answer/9876937?hl=zh-Hant)確認檢舉內容、檢舉作者、封鎖及管理的實際路徑；無法提供時先排除相關入口及分享匯入路徑，保留本機參考圖。 |

一般求助和分享相機技術摘要是兩個動作。支援、隱私與公開回饋入口不受工作坊開關限制，連結不帶草稿。技術摘要只在本機產生，先檢視、再由使用者在系統選單選擇分享對象；切換問題類別後要重新檢視。開啟網頁、叫出選單或取消都不算已送達。第一輪私人求助不需要另建工單服務。

政策頁可開啟不代表 App 已接上，也不證明網站表單或審核已通過。由網站維護方處理公開政策和表單，Open EOS 負責入口、失敗退路及送出前的資料邊界。送審前照[應用程式內容](https://support.google.com/googleplay/android-developer/answer/9859455?hl=zh-Hant)、[使用者資料](https://support.google.com/googleplay/android-developer/answer/10144311?hl=zh-Hant)與[資料安全性](https://support.google.com/googleplay/android-developer/answer/10787469?hl=zh-Hant)逐項核對；準備實際截圖、非官方身分、支援語言、既有限制及存取指引。

[特定新個人帳戶](https://support.google.com/googleplay/android-developer/answer/14151465?hl=zh-Hant)申請正式發布前有至少 12 人連續加入封測 14 天的要求。先查自己的 Console；不是開始封測的前置條件，也不能用另一款 App 的測試取代。

## 哪些事不擋第一包

- [#244](https://github.com/js051/open-eos-control/issues/244) 分開記錄 Android 保存、系統視窗及 iOS 快門；[#245](https://github.com/js051/open-eos-control/issues/245) 的 iOS 選單偶發問題另追。已綠的測試不等於偶發根因消失。
- [R5 Mark II](https://github.com/js051/open-eos-control/issues/243) 的 HTTPS 與 [5D Mark III](https://github.com/js051/open-eos-control/issues/256) 的 USB 依機型、韌體與實際證據說明；不放寬憑證驗證、不用相近機型推論相容。未確認的機型不列入承諾。
- 每個 PR 只回答一個新問題。沿用對應路徑的 CI；相同內容優先讀既有證據。若卡在外部裝置或帳號，寫下尚缺的操作與責任方即可。資料遺失、誤操作、未授權分享、無法安裝或核心拍攝流程中斷則先修。
