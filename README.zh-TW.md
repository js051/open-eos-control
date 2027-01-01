# Open EOS Control

[English](README.md) | 繁體中文

Open EOS Control 是一個非官方、開源的 Canon EOS 控制專案。第一個真機優先目標是 Canon EOS R6 Mark III，架構上讓 PC、iOS、Android 三端共用同一套相機控制概念。

目前的開發預覽版為 [v0.13.0](docs/releases/v0.13.0.md)（main 的來源版本，尚未發布）；最新已發布版本為 [v0.12.0](https://github.com/js051/open-eos-control/releases/tag/v0.12.0)。開發預覽版用途是測試與收集貢獻者回饋，不建議用於正式拍攝流程。

尚未發布的來源新增本次直接 CCAPI 連線的前景 JPEG 自動交付，限 Android 10+ 且須明確啟用。兩次完整、有界的起始清單就緒後，新觀察到且新鮮大小穩定的 JPEG 原檔才以單次下載保存至手機 Gallery，並顯示排隊進度與停止／清理結果。既有檔案不補匯入，新 ID 也不保證由本次快門產生；返回前景或重新連線不會自動重啟。Camera Import artifact 1.1.0／wire 1.0 維持不變。 本次清單保留最多 100 張已公開 JPEG 原檔；明確停止自動匯入後，即使相機斷線也能選片交接至相容 Serein，核對本地完整長度、hash 與工作階段回執。iOS Live View 改用明確按鈕選取點按對焦／白平衡，切換選項不發送相機命令。

iOS 前景 JPEG 來源新增每次選擇 Files 資料夾的交付流程，分開記錄 App 私有準備與外部複製結果；取消會等已開始的供應商作業實際結束。Native 編譯、XCTest 與裝置／provider 驗收仍待執行，詳見[實作與驗收範圍](docs/validation/ios-foreground-files-delivery-2026-10-13.zh-TW.md)。

關閉 PC 或 Android HTTP 圖片預覽會取消其 client 請求。Android USB 圖片讀取與影片準備仍沿用原本的完成流程：關閉後媒體操作可能持續忙碌，晚到失敗也可能成為全域錯誤。取消 Bridge HTTP 請求不代表上游相機 I/O 已停止；原檔保存有獨立的取消歸屬。篩選不代表全卡已掃描，下載紀錄也不驗證檔案仍存在或來源 checksum。新增證據來自自動測試／fixture；實體相機、手機、USB 與第三方文件提供者驗證仍待完成。升級注意、最終證據與其餘限制請見[發行說明](docs/releases/v0.13.0.md)。

這個專案不是只做 CCAPI。目前驗證最完整的是 Wi-Fi 上的 CCAPI；Android 也已有標準 USB/PTP backend 與依能力開放的 Canon EOS 控制。Android 與 iOS 現在都能透過同一套 camera contract 使用可執行的 Desktop Bridge，控制以 USB 接在電腦上的相機。Canon USB 路徑以固定版本的 libgphoto2 行為為依據並有可重現測試，但仍需留下 R6 Mark III 真機驗證紀錄。PC bridge 可透過開源 `gphoto2` USB 或原生 HTTP CCAPI 提供經測試的 API 與內建響應式控制介面。原生 Swift CCAPI／Desktop Bridge client 與 iOS 17 SwiftUI App 已實作，具英文／繁中介面及 iPhone Simulator 測試；實體 iPhone 與相機驗證仍待完成。

## 專案結構

```text
open-eos-control/
  android/       Android App，Kotlin + Jetpack Compose
  bridge/        PC 相機橋接服務與控制介面，Python + FastAPI + gphoto2
  ios/           原生 Swift 相機 core 與 iOS App workspace
  simulator/     假的 Canon CCAPI 相機伺服器
  docs/          架構、傳輸層與 bridge 設計文件
```

## 目前 Android App

用 Android Studio 開啟 `android/`。

目前功能包含：

- 直接輸入 CCAPI 相機 URL，並提供 HTTP/HTTPS preset
- 可選填 CCAPI Basic Authentication 帳號與密碼
- 相機 HTTP 與 RTP socket 綁定可達相機的 Wi-Fi route，行動網路可保持開啟，並可重新整理已驗證的預設網路診斷
- Dev simulator preset
- Connect、refresh、disconnect
- 顯示相機身分、transport、profile 與電池；CCAPI、USB/PTP 或桌面橋接有回報時，亦顯示記憶卡數、總容量、可用容量及剩餘可拍張數
- Android、iOS 與 PC 依能力讀取 Canon CCAPI 可拍攝資訊。拍照模式優先顯示相機即時剩餘張數，錄影模式顯示精確剩餘錄影時間；相機未公告 `/shooting/information/recordable` 或回傳無效資料時，才退回既有儲存空間摘要
- Android、iOS 與 PC 依能力顯示 Canon CCAPI 鏡頭與溫度狀態。拍照、開始錄影或啟動 Live View 前會重新讀取相機公告的溫度限制，並以繁中／英文警告說明原因；停止與釋放命令仍保持可用，避免相機留在作用中狀態
- 顯示有數量上限且遮蔽敏感資訊的能力證據，包括探索來源、根清單／developer 清單／identity 的結構化嘗試紀錄、協定版本、相機公告命令、可寫設定，以及本次工作階段中確實成功的操作；追蹤不含回應值、raw JSON、相機 origin、帳密或例外文字
- Android、iOS 與 PC 都提供工作階段限定的真機驗證，只列出相機已公告且本次操作確實成功的功能；必須再由操作人員確認相機端結果，模擬器／離線預覽不能充當證據，複製的隱私安全 Markdown 會以平台原生 SHA-256 綁定對應診斷報告
- Android、iOS 與 PC 都提供依能力開放的相機日期／時間同步。直接 CCAPI 必須同時公告 GET 與 PUT `/functions/datetime`，寫入 Canon 指定的 RFC 1123 時間與 DST 狀態後再回讀驗證。Android 直接 USB 會透過 `SetDevicePropValueEx` 寫入相機公告的 Canon EOS `UTCTime (0xD17C)` 或 `CameraTime (0xD113)` UINT32，並要求收到相符的屬性事件。Desktop Bridge USB 必須同時取得相機公告的可寫 libgphoto2 `syncdatetimeutc`／`syncdatetime` action 與對應 `datetimeutc`／`datetime`，執行後強制重新讀取 config，且回報時間須落在操作時間區間前後十秒內。
- Android USB/PTP 權限與介面診斷、實際 PTP session、相機身分、儲存卡、媒體瀏覽／縮圖／下載／刪除、依能力開放且具有精確回讀的標準 `SendObjectInfo`／`SendObject` 媒體上傳、由描述符嚴格控管的標準 MTP 媒體評分、相機有公告時的標準拍照／屬性控制，以及依能力開放的 Canon `GetEvent` 機身操作與相機時鐘同步。只有手機與記憶卡兩條路徑都可執行時才顯示拍攝儲存位置選擇；選擇手機會把 Canon 主機 RAM JPEG／RAW 原子傳輸至 App 私有 Media。另包含 Canon EOS 遠端快門、半按、保證取消的原生 AF-ON、拍攝模式、ISO／Tv／Av／白平衡、曝光補償、色溫、白平衡偏移、色彩空間、畫面比例、電動變焦速度、自動關閉電源、自動亮度優化、高 ISO 感光度消除雜訊、AEB、需相符事件回讀的錄影開始／停止、具精確回讀的擁有者／作者／著作權／相機暱稱、自動對焦操作／方式、連續自動對焦、驅動、測光、相片風格、各卡槽 RAW／cRAW／JPEG 畫質、短片伺服自動對焦、焦點移動與 JPEG Live View
- Desktop Bridge 掃描、Bearer 驗證、多相機選擇、session、動態能力／設定、拍攝、AF-ON、Live View、焦點移動，以及依能力提供且可顯示進度／取消的媒體縮圖／上傳／下載／刪除。直接 CCAPI 只有在相機公告內容 `PUT` 時才提供檔案保護、封存狀態、0–5 評分與 0／90／180／270 度顯示旋轉，且每次寫入後都會透過 `kind=info` 回讀驗證；不會宣稱沒有依據的上傳端點。libgphoto2 只有在 runtime 回報 File Upload 且儲存空間可寫時才開放上傳，完成後必須重新列出相機媒體並核對檔名與大小。其路徑也包含經 runtime 探測的 `gphoto2 --wait-event` 機身／媒體同步、R6 Mark III 自動對焦啟動／取消 action、各卡槽影像畫質、白平衡偏移、畫面比例、電動變焦速度、安全的自動關機與自動亮度優化選項、只在可寫 TEXT 路徑出現並強制同路徑精確回讀的擁有者／作者／著作權／暱稱，以及可選擇寫入記憶卡或將主機 RAM 拍攝原子轉存到 Bridge 媒體庫的儲存位置
- Live view 畫面，自動/手動更新與 FPS 控制
- Android Live View 監看輔助會對解碼後的 JPEG／USB／Bridge 影格套用匯入的 3D `.cube` LUT，並以有界 120x80 背景分析提供互斥的亮度直方圖或 64x64 亮度波形圖、可調斑馬紋、偽色、峰值對焦、16:9／2.39:1／1:1／4:3 畫幅框線、動作／標題安全區域，以及 1.33x／1.5x／1.8x／2x 變形鏡頭反擠壓。LUT 使用單一 conflated worker 處理最新影格，不會累積工作；原生 RTP 保留零拷貝表面，因此 LUT 與像素分析停用，只保留幾何型框線與反擠壓。
- iOS Live View 監看輔助使用單一 conflated worker 搭配 Core Image `CIColorCube` 套用匯入的 3D `.cube` LUT，並沿用相同的有界 120x80 分析契約，支援解碼後 JPEG／Bridge 影格的直方圖／亮度波形圖選擇、斑馬紋、偽色、峰值對焦、畫幅框線、安全區域與反擠壓；RTP 保留原生 sample-buffer 顯示，因此只開放幾何型功能。
- PC 控制介面透過浮點 WebGL2 3D texture 與明確的三線性插值，對 Bridge 解碼影格與本機 UVC／HDMI 視訊輸入套用匯入的 3D `.cube` LUT，再執行同一套有界 120x80 分析。監看輔助視窗也提供直方圖／亮度波形圖、斑馬紋、偽色、峰值對焦、畫幅框線、安全區域與變形鏡頭反擠壓，不會改動相機命令或偽造拍攝結果。本機視訊只替換取景畫面，Bridge session 仍持續控制相機；裝置 ID／名稱及 LUT 檔名／標題只留在記憶體且不會寫入診斷。相機媒體下載會顯示位元組進度並可取消；一般檔案使用串流式瀏覽器下載 fallback，未知大小或至少 64 MiB 的檔案則在瀏覽器支援時直接寫入具暫存保護的目的檔。

LUT 匯入刻意只支援有界的 3D `.cube` 子集：2 到 64 階、Red-fast 資料列、`DOMAIN_MIN`／`DOMAIN_MAX` 或 `LUT_3D_INPUT_RANGE`、有限數值與三線性顯示插值。混合 1D／shaper LUT 或超過 16 MiB 的檔案會回報明確錯誤；專案不重新散布 Canon 或第三方 LUT。
- Android、iOS 與 PC 上依能力開放的 Canon CCAPI Live View，AUTO 依序嘗試 RTP H.264、持續 multipart JPEG、JPEG 輪詢，並限制 1-30 FPS 顯示／輸出幀率。JPEG 與 multipart 必須在同一 API 版本公告一般 `POST /shooting/liveview` 啟動，以及明確的總停止策略：相符的 `DELETE`，或相機只公告 POST 時使用 Canon 文件中的 POST-off payload。Multipart 另要求 `GET`／`DELETE /shooting/liveview/multipart`，背景持續排空資料但只保留最新一張有界完整 JPEG；multipart DELETE 被相機拒絕時仍必定執行總停止。JPEG 第一張遇到 HTTP 503 `Mode not supported` 才條件式降到 `small`，不會依機型永久猜測尺寸。RTP 使用可達路由的 UDP、RFC 3550／RFC 6184、手機原生顯示或 PC PyAV 解碼；Android 另要求五秒內收到具 SPS/PPS 的可解碼關鍵畫面，失敗會先完整清理再讓 AUTO 降級，診斷則保留封包、access unit、keyframe 與 ready 證據。各來源只會在完整能力條件成立時顯示
- Android、iOS 與 PC 依能力提供 Photo 模式 Live View 動態放大。直接 CCAPI 必須在同一 API 版本公告 `GET`／`PUT /shooting/settings/lvzoom`，只接受 Canon 文件的字串 `1`／`5`／`10` ability，以字串寫入並在每次 PUT 後 GET 回讀確認；Android USB/PTP 與 libgphoto2 仍只保留各自已有依據的 1x／5x，不會自行宣稱 10x
- ISO、shutter、aperture、white balance 與動態 advanced settings，包含相機公告的 Canon CCAPI RAW／JPEG／HEIF 畫質、有界 B/A／M/G 白平衡偏移，以及相機同版本同時公告 GET／POST 時才出現的官方 0-100 變焦控制。變焦使用整數 POST；普通 EOS／鏡頭組合未提供此端點時會完全隱藏
- Android、iOS 與 PC 依能力提供 Canon CCAPI 雙卡選擇。Photo 與 Video 分別顯示相片／影片記錄卡；只有相機在同一 API 版本公告成對 GET／PUT，且回傳 `none`、`card1`、`card2` 的有效選項時才出現，寫入保留精確協定值，畸形或只有單一選項的回應不會形成可操作控制
- Android、iOS 與 PC 依能力提供 Canon CCAPI 檔名控制。只有同一 API 版本完整公告七個文件化 GET／PUT 資源，且所有目前值與 ability 都通過驗證時才出現；Photo 提供相片檔名模式與兩組自訂前綴，Video 提供索引、Reel、Clip 與自訂名稱。寫入會保留 Canon 各端點要求的字串／整數型別並完成整組回讀驗證；USB/PTP 與 libgphoto2 不會宣稱推測出的等效功能
- Android、iOS 與 PC 依能力提供 Canon CCAPI 錄音音量控制。Video 設定只有在相機於同一 API 版本公告成對 GET／PUT，並回傳有效的有界整數範圍後，才顯示類似 0–63 的離散滑桿；每次寫入前會重新讀取範圍並送出 Canon 要求的整數 `value`。Still 模式、錄音設定不是手動、錄影進行中、畸形或過期能力都會維持真實的不可用／錯誤狀態
- Android、iOS 與 PC 依能力提供 Canon CCAPI 錄音模式、風聲抑制與衰減器。Video 設定只顯示同一 API 版本成對 GET／PUT 所回傳且符合 Canon 文件的字串選項；寫入前會重新讀取 ability，忙碌、錄影中、Still 模式或錄音停用等相機錯誤不會被偽裝成成功
- Android、iOS 與 PC 依能力提供 Canon CCAPI 機身提示音與螢幕自動關閉時間。More Settings 只顯示同一 API 版本成對 GET／PUT 回傳的 Canon 文件值；每次寫入前會重新讀取兩個資源並保留精確字串，畸形、過期、單一選項、跨版本、忙碌或錄影中狀態不會被偽裝成成功
- Android、iOS 與 PC 依能力提供 Canon CCAPI 自動關機時間與立即讓相機休眠。定時選項只接受同一 API 版本成對 GET／PUT 回傳的文件值 `30`／`60`／`120`／`180`／`300`／`600`／`disable`，寫入前會重新讀取相機 ability。特殊值 `immediately` 不會混入一般選單；只有相機明確公告時才顯示為需再次確認的獨立動作，並在相機以 HTTP 202 接受後停止本機 Live View 工作及中斷連線。libgphoto2 與 Android USB 保留已有依據的定時設定，但不宣稱尚未證實的立即休眠命令
- Android、iOS 與 PC 依能力提供需再次確認的 Canon CCAPI 感光元件清潔。只有相機公告 `POST /functions/sensorcleaning` 時才顯示，送出 Canon 要求的嚴格布林關機選項並要求 HTTP 200；一般清潔完成後恢復 Live View，選擇清潔後關機則中斷連線。libgphoto2 與 Android USB 不宣稱沒有可靠公開依據的等效命令
- Android、iOS 與 PC 依能力提供 Canon CCAPI 對焦包圍拍攝。Photo 設定只有在相機於同一 API 版本公告成對 GET／PUT，且根開關回傳有效文件值後，才顯示開關、類似 2–999 張的拍攝張數滑桿、對焦增量滑桿與曝光平滑；每次寫入前會重新讀取四個資源並送出精確字串或整數。Movie 模式、忙碌／拍攝中、畸形 ability 或過期值都維持真實的不可用／錯誤狀態
- Android、iOS 與 PC 依能力提供 Canon CCAPI 短片畫質、高格率、短片裁切與錄影格式。Video 設定只接受同一 API 版本成對 GET／PUT 回傳的有效字串 ability，每次寫入前重新讀取全部已公告短片資源；Canon 短片畫質 token 會顯示為可讀的尺寸／格率／壓縮摘要，但寫回相機時仍保留原始值。Still 模式、錄影中、畸形、過期或跨版本狀態都維持不可用或真實失敗
- 可選跟隨系統、英文或繁體中文；相機公告的設定值會本地化顯示，寫入時仍保留精確的協定原值
- 固定於底部的拍照／錄影模式選擇器會在快門旁持續顯示目前操作情境。相機有公告時會優先使用同一 CCAPI 版本的 `GET`／`POST /shooting/control/moviemode`；否則只在 shooting mode 有相符可寫值時同步機身，兩者都沒有時才維持 App 操作情境。Movie Mode 送出 `{"action":"on|off"}`，與 `recbutton` 開始／停止錄影是不同命令。模式文字與短選取底線會在固定、避開實體邊緣的 48dp 觸控槽內一起旋轉，因此手機側放時不會把整塊選取背景變成遭裁切的直條。模式與曝光寫入期間都會鎖定，完成後再對齊相機確認值，因此遭拒或重疊的請求不會看起來像已套用。
- 相機式方向行為：App 固定在裝置自然顯示軸，拍攝布局與設定面板外框不換位，只旋轉需要隨方向閱讀的內容。Activity 會在啟動前景方向感測器前先讀取 Android 系統「自動旋轉」政策；即使 Quick Settings 暫時取得焦點，公開設定通知也會立刻套用，回到 App 時再核對一次，旋轉鎖定期間則完全停用方向感測器。HUD 短標示與曝光值會在固定方形控制槽內轉向，電量與儲存空間採圖示在上、精確數值在下的原子槽，完整資料仍可從無障礙描述與狀態面板查看。完整取景提示在 0／180 度採置中堆疊，在 90／270 度改用依取景區長軸量測的橫列，繁中與英文說明都不刪除；捲動設定則交換內部量測軸並使用整個固定面板，不移動快門、曝光列或工具列。
- REC 開始/停止
- Canon 座標 Tap AF：只有相機公告 `PUT afframeposition` 且詳細 Live View 提供影像座標時才開放，不會把 0..1 座標直接猜測成機身命令
- Canon 點選白平衡：只有相機公告 `POST clickwb` 且詳細 Live View 提供影像座標時才開放，取景畫面可切換點選對焦／點選白平衡
- 獨立 AF-ON：CCAPI 使用相機公告的自動對焦命令；Canon USB 優先使用 `DoAf`／`AfCancel`，沒有這組專用操作時才以確實釋放的半按流程作為後備
- 依相機公告能力執行手動快門半按，並保證送出釋放命令
- CCAPI、Android USB/PTP、Desktop Bridge、PC 與 iOS 共用依能力開放的 Bulb 長曝光：只有相機公告 Bulb 模式與完整按壓／釋放路徑時，中央快門才切換成可計時的開始／停止控制；曝光期間暫停主動 JPEG 輪詢，失敗可重試釋放，結束工作階段也會盡力釋放快門
- Android、iOS 與 PC 的媒體瀏覽預設使用有界的「最近」範圍：請求最新 61 筆、顯示 60 筆，並清楚標示卡內是否尚有更多；使用者選擇「整張卡」後，才完整讀取相機公告的所有媒體分頁，且不設固定筆數、分頁數或目錄深度截斷。走訪過程會驗證同源資源、公平取樣照片／影片分流目錄、偵測目錄循環、拒絕異常分頁數；行動版仍可取消。受限的直接 CCAPI 請求會提早停止媒體 leaf 分頁，libgphoto2 則仍須完成單次遞迴 CLI 列舉後再回傳有界結果。行動版採延遲載入且最多保留 96 張縮圖的 LRU 快取；PC 每頁只呈現 72 筆並最多保留 96 個可釋放的縮圖 URL，因此大容量記憶卡不會把所有結果同時變成畫面節點或解碼影像。相片／RAW 可全螢幕縮放預覽，Android、iOS 與 PC 影片則使用可取消的位元組範圍串流播放，不會先把整支影片載入記憶體。PC 瀏覽器、Android 與 iOS Desktop Bridge 播放會為每支開啟的影片建立一個隨機、15 分鐘有效的 capability URL，讓重複 seek 共用同一份暫存檔；URL 綁定單一 session／媒體，兩個原生 client 都會驗證同源，診斷不會輸出，最後一個串流關閉後撤銷，session 結束時也必定失效。Android USB/PTP 與 Desktop Bridge JPEG／PNG 預覽仍依能力開放且上限 32 MiB。串流下載與檔案選擇器上傳提供進度／取消，刪除必須確認，Canon CCAPI 檔案保護、封存、評分與顯示旋轉都需精確回讀。Android 直接 USB 上傳必須同時有標準 PTP `SendObjectInfo`／`SendObject`、可寫記憶卡、相機公告的相符格式、精確位元組數與 ObjectInfo 回讀；Desktop Bridge 則必須有 libgphoto2 runtime File Upload 證據並重新核對檔名與大小。Android、iOS 與 PC 在能力不足時都隱藏上傳，直接 CCAPI 也不會收到推測出的上傳請求。Android 直接 USB 另在相機公告 `SetObjectProtection` 時支援標準 PTP 記憶卡檔案保護，且必須精確回讀 ObjectInfo。標準 MTP `Rating (0xDC8A)` 只有在相機公告四個 object-property 操作、該物件格式回傳可寫的 `UINT16` 描述符並明確允許 `0／20／40／60／80／100`，且實際記憶卡物件讀值成功後才會出現；UI 五星對應這六個 wire 值，非整星值保留為未知，每次寫入後都必須從同一 handle 精確回讀。未知狀態與 App 私有的手機端拍攝檔案不顯示不支援的操作。USB 封存／顯示旋轉與 libgphoto2 單筆媒體 metadata 寫入仍不提供；已驗證協定的相機擁有者／作者／著作權／暱稱屬於機身設定，不是媒體項目修改。
- 即使相機不支援修改單筆 metadata，唯讀媒體詳細資訊仍可開啟。Android USB/PTP 與 Desktop Bridge 會保留已知 MIME 類型、精確檔案大小與原始像素尺寸，不推測相機未提供的值。
- 可把單一相機素材或 Android 媒體多選結果交接至相容的 Serein 接收端。Open EOS Control 會完整暫存並計算每個原檔的雜湊，只授予暫時、唯讀的 `content://` 存取，並只接受工作階段相符且通過驗證的回執；相機媒體不會因此被刪除或修改。
- 開發中的「本次已儲存的 JPEG」清單保留最近 100 張已公開至 Gallery 的原檔。明確停止前景自動儲存後，相機斷線也能將選取原檔交給相容的 Serein；先核本地長度與雜湊，兩種來源共用單一交接責任。清除只移除參照。詳見[驗收範圍](docs/validation/android-saved-jpeg-handoff-2026-10-07.zh-TW.md)，裝置 runtime 與真機證據另有門檻。

預設直連相機 URL：

```text
http://192.168.1.2:8080
https://192.168.1.2:443
```

真機測試時，請以相機 CCAPI 設定畫面顯示的 IP 與 port 為準。

Android 直連相機時，只會把相機 HTTP 與 RTP 流量綁定到可達相機的 Wi-Fi `Network`，不會綁定整個 App process，因此行動數據可繼續提供其他網路流量。在 Debug 按 Refresh 會重新讀取相機 route、相機網路是否仍存在、行動網路驗證狀態、系統預設 transport 與預設網路驗證狀態；只有相機流量確實綁定仍存在的 Wi-Fi，且 Android 當下以已驗證的行動網路作為預設網路時，才會顯示 `wifiCellularCoexistence=true`。App 不會只因行動數據 radio 存在就宣稱已可共存；若沒有任何 Wi-Fi route 能到達相機，連線會顯示明確錯誤。

Android 透過 HTTPS 直連 CCAPI 時，憑證必須受系統信任，且與輸入的位址相符。把相機的自簽憑證安裝到手機的「使用者憑證」不會讓這個 App 信任它。如果相機也提供 HTTP，可在隔離的相機網路內使用機身顯示的 HTTP 位址。如果相機只提供自簽 HTTPS，目前版本無法直連，也沒有單獨信任某台相機的設定。可參考 [EOS R5 Mark II 使用者回報](https://github.com/js051/open-eos-control/issues/243)與 [Android 憑證信任預設值](https://developer.android.com/privacy-and-security/security-config#CustomTrust)。

Android Emulator 搭配本機 simulator：

```text
http://10.0.2.2:18080
```

實體 Android 手機搭配本機 simulator 時，先在電腦啟動 simulator，然後在 App 輸入電腦的區網 IP：

```text
http://<computer-lan-ip>:18080
```

Android 相簿下載在 Android 10 以上會將系統認識的圖片／影片直接存到 `Pictures/<相機型號>/`，對齊已確認的 Camera Connect 位置，保留原始位元組與內嵌 metadata。不支援的格式（包含部分手機上的 CR3）及 Android 8/9 使用系統檔案選擇器；仍提供「另存至其他資料夾」。不保證第三方相簿可顯示所有 RAW。[範圍與證據](docs/validation/android-gallery-downloads-2026-09-08.zh-TW.md)。

## 建置與測試

repo 內有 `android/local.properties.example`。你可以在本機建立 `android/local.properties` 指到 Android SDK 路徑；這個檔案已經被 git ignore。

在這台 Windows 開發機上，建議用 helper script，讓 Gradle 使用 Android Studio 內建的 JDK 17：

```powershell
.\scripts\android-gradle.ps1 :app:testDebugUnitTest
.\scripts\android-gradle.ps1 connectedDebugAndroidTest
.\scripts\android-gradle.ps1 :app:assembleDebug
```

`connectedDebugAndroidTest` 需要先啟動 Android 模擬器或接上裝置。Compose 測試涵蓋連線、控制、Debug、媒體、語言選擇、離線預覽，以及 `360 x 800` 直向、`800 x 360` 橫向和 `1.5x` 字體下主要控制是否保持可見。

若要納入 Android UI 到 HTTP Simulator 的真實路徑，請在另一個終端啟動假相機，並要求裝置測試必須連線成功：

```powershell
Set-Location simulator
python -m pip install -e .
python -m uvicorn main:app --host 0.0.0.0 --port 18080
```

```powershell
.\scripts\android-gradle.ps1 connectedDebugAndroidTest `
  -Pandroid.testInstrumentationRunnerArguments.requireSimulator=true
```

這會透過 `10.0.2.2` 執行兩條必跑流程。Simulator preset 負責完整 App 控制，包括解碼 Live View、曝光、拍照、對焦、錄影、Bulb、媒體預覽／刪除與斷線；另一條 HTTP preset 會明確停用 Simulator 捷徑，要求走 Canon `/ccapi` discovery、版本化 ISO／拍照／JPEG endpoint、Canon 1.1 event polling、免手動 Refresh 的機身端 ISO 同步，以及 GET／DELETE 清理。受影響的 pull request 會執行兩條路徑；`main` acceptance 核對成功 PR 的 tree，不重跑產品測試；它們仍是可重現的協定證據，不能取代真機驗證。

debug APK 會輸出到：

```text
android/app/build/outputs/apk/debug/app-debug.apk
```

GitHub Actions 依 pull request 變更路徑選擇受影響的 Android、iOS、Desktop Bridge、Windows、Simulator 與契約工作。版本宣告會觸發相關平台工作；未變更的 standalone iOS Core 可刻意略過，先前通過且來源完全相同的 Core 證據另行標示；同一 PR 被新提交取代的舊 run 會自動取消，唯一的 `ci-complete` check 才代表 PR 已可合併。

開發版完全由 GitHub Actions 線上建置，但不再於 PR、`main` 與 tag 三階段重跑同一套完整矩陣。PR 通過後會產生不可變的 Bridge 與 Windows 候選包；`Main acceptance` 先確認 squash merge 的 Git tree 與該成功 PR 完全相同；只有產品版本變更時才加入固定開發簽章的 Android APK、沿用已測試的 Bridge／Windows／契約 payload，把六個 payload 記入 `BUILD-PROVENANCE.json`，並上傳以 commit 定址的單一候選包。相符的 `vX.Y.Z` tag 只能發布這份已接受候選包、release notes 與 SHA-256 校驗檔。狀態定義與發版步驟請見[開發流程](docs/development-workflow.md)。

iOS App 會在 iPhone Simulator 完成編譯與測試，但 Release 不會附上可安裝的 IPA。實體裝置發行需要 Apple Developer Team、distribution certificate 與相符的 provisioning profile；這些簽章憑證都不會存放在公開 repository。

## iOS App 與相機 Core

`ios/OpenEOSCore` 是原生 Swift Package，包含 CCAPI 與具 Bearer 驗證的 Desktop Bridge client。CCAPI 會解析 Canon 公告的同源完整 `url` 或相對 `path`，再依 API 版本與 operation 建立能力；除了完整 JPEG 輪詢與持續 multipart Live View 生命週期，也會在相機公告兩個 RTP operation 時驗證 Canon SDP、RFC 3550 與 RFC 6184 H.264 access unit，並負責精確清理 RTP start／stop。Bridge 會驗證服務、掃描 USB 相機、管理 session，並把動態能力映射到同一套模型。兩條路徑都依能力支援設定控制、Live View、拍照、相機時鐘同步、Bulb 計時開始／停止、獨立自動對焦、半按、錄影、對焦、媒體瀏覽／下載／刪除，以及含版本、產生時間、公告／實測差異與有界能力證據的診斷報告；帳密與相機序號都會遮蔽。直接 CCAPI 的整卡媒體遍歷沒有固定總筆數、頁數或目錄深度上限；有界的最近媒體遍歷會提早停止已取得足量資料的 leaf，同時仍取樣照片／影片 sibling 目錄。完成的頁面會在其餘頁面仍載入時先發布，手動載入也可以取消。套件包含可重現的 HTTP 契約測試，並由 macOS GitHub Actions job 實際編譯：

```bash
cd ios/OpenEOSCore
swift test
```

`ios/OpenEOSControl` 是 iOS 17 SwiftUI App，提供 CCAPI 直接連線，或輸入 Desktop Bridge URL／token 後掃描並選擇 USB 相機；同時具備離線 UI 預覽、依能力開放的拍照／錄影與手動焦點驅動、JPEG 輪詢／multipart 或相機公告的 RTP H.264 Live View、曝光設定 sheet、可切換最近／整張卡且在 CCAPI 分頁持續抵達時操作的篩選與日期分組媒體網格、可縮放相片預覽、具認證的 AVFoundation 位元組範圍影片播放、具真實位元組進度與取消操作的檔案式媒體傳輸、需確認後執行的刪除、遮蔽敏感資料的診斷、手動語言選擇，以及安全的直向／橫向布局。RTP 使用同子網 Wi-Fi IPv4、限定 Wi-Fi 的 Network.framework UDP listener 與原生 sample-buffer 顯示；multipart 使用 URLSession 串流 delegate 與最新幀合併。AUTO 依 RTP、multipart、輪詢順序完整清理後降級，FPS 維持 1-30 顯示上限。Bridge token 與 CCAPI 密碼都只留在記憶體。整個視窗不會上下顛倒，只有關鍵控制會依實體裝置方向旋轉。

在具備 Xcode 與 XcodeGen 的 macOS 主機執行：

```bash
brew install xcodegen
cd ios/OpenEOSControl
xcodegen generate
open OpenEOSControl.xcodeproj
```

GitHub Actions 會建置未簽章的 Simulator App bundle、確認 ICON／語系／區網／方向 metadata，執行 App unit tests，並在 iPhone Simulator 執行 UI 流程。v0.11.0 已接受的產品來源通過 14 個流程方法及 1 個含 14 邊界案例的幾何方法；精確 head 與 run 記於發行說明。Simulator preset 的網路流程會從正式 SwiftUI -> `CameraAppState` -> `OpenEOSCore` 路徑驗證已解碼 Live View、曝光、拍照、對焦、錄影、Bulb、媒體預覽／刪除與斷線；另一條 HTTP preset 流程會明確選擇 Canon client contract，要求完成 `/ccapi` discovery、版本化 JPEG Live View、Canon 1.1 long polling、免手動 Refresh 的機身端 ISO／拍照媒體同步，以及 GET／DELETE 清理。事件刷新不會覆蓋較新的互動操作，遇到媒體工作進行中也會等待後重新讀取。workflow 明確使用 `CODE_SIGNING_ALLOWED=NO`，因此這個 build 無法安裝到實體 iPhone，也不會作為 IPA 發布；可重現的 Simulator 證據仍不能取代實體 iPhone 與 EOS R6 Mark III 的驗證紀錄。細節請見 [docs/ios-ccapi.md](docs/ios-ccapi.md)。

## Camera Import 契約

開發中的 [Android 原檔交接與可選接收端宣告](docs/validation/android-camera-import-review.zh-TW.md)涵蓋已存副本核對、RAW＋JPEG 分批及只重試失敗項目。接收端宣告獨立於傳輸契約。

Android [攝影工具](docs/validation/android-photography-tools.zh-TW.md)可開啟指定作品、原始討論、產品支援，並將選定的配方版本交給相容的編修端。各入口可停用，拍攝不用帳號；相機 App 不會代為上傳照片、診斷或發文。

**照著拍（Android 開發中）：** 從攝影工具選一張本機照片，可與取景畫面並排比較或調整疊圖透明度。設定由你手動調整，監看 LUT 和參考圖都不會寫進原檔。本機參考可離線使用，仍待以作者授權的正式社群作品驗收。

`contracts/camera-import/v1` 定義把相機媒體交給相簿或編修 App 的版本化邊界。Open EOS Control 保有 CCAPI／PTP／Bridge session、能力偵測、相機媒體 representations、可恢復傳輸與 transport 完整性證據；Serein 等消費端則負責 staging、完整內容雜湊、Catalog 原子提交、RAW／JPG 顯影、sidecar、匯出與長期相簿管理。Android 可用暫時唯讀授權把單一素材或多選結果交給已安裝的相容接收端，且必須驗證回傳的整批回執後才會顯示成功。

從 v0.6.0 Development Preview 起，Release 會附帶 JSON Schema／fixtures ZIP 與純 Kotlin contract JAR，使用獨立的契約 artifact 版號，並納入 Release provenance 與 checksum。契約會拒絕 transport locator 與私人識別資料；群組資訊只能當提示；精確重複只接受可信的完整強雜湊，或消費端完整收完後計算的 SHA-256；匯入 receipt 永遠不授權刪除相機媒體。詳見 [繁中契約說明](contracts/camera-import/v1/README.zh-TW.md)。

## Desktop Bridge

公開版 Bridge 現在會列出 fail-closed 的 `edsdk` engine，但它只有具版本的 SDK-neutral Python provider 契約。Release 不包含可運作的 provider、Canon SDK binary、header、文件、常數或 ABI 宣告，因此真正 EDSDK 控制仍屬研究；設計與授權界線見 [EDSDK provider 文件](docs/edsdk-provider.md)。

Desktop Bridge 是可執行的本機服務，也是 PC 控制 App。它可以透過 `gphoto2` 控制 USB 相機，也能不依賴 `gphoto2`，直接連接相機的無線 CCAPI endpoint。API 與內建介面都會依所選 engine 與相機實際公告的能力，開放身分、狀態、設定、拍照、Bulb 計時開始／停止、AF-ON、半按快門、錄影、焦點前後移動、座標 Tap AF 或點選白平衡、JPEG 或相機公告的 RTP H.264 Live View、需身分驗證的按需媒體縮圖、串流下載、需確認後執行的刪除，以及含版本、時間與公告／實測差異且不包含帳密或相機序號的診斷。libgphoto2 設定映射包含 R6 Mark III 白平衡偏移、各卡槽影像畫質、畫面比例、電動變焦速度、自動關閉電源與拍攝儲存位置；仍須相機實際公告可寫 choices，未記載的 `0xFFFFFFFF` 電源值會被拒絕，只有單一選項的進階控制不會顯示。選擇「記憶卡」時沿用相機端拍攝；選擇「電腦（Internal RAM／SDRAM）」時，必須由相機公告 image capture，並使用 gPhoto2 的 capture-and-download 生命週期。檔案在下載並刪除相機端暫存物件前只存在同磁碟 staging，命令成功後才原子移入 Bridge 媒體庫，供縮圖、串流下載與刪除。PC RTP 會驗證 Canon SDP，以 RFC 3550／RFC 6184 接收與重組 H.264，由 PyAV／FFmpeg 解碼，再透過既有 Bridge endpoint 輸出受 FPS 上限控制的 JPEG；若 SDP 同時公告 in-band RFC 6416 `MP4A-LATM/48000`，另一個獨立接收器會輸出有界 48 kHz stereo PCM，只有使用者按下喇叭控制後才透過 WebAudio 播放，音訊失敗不會中止影像。直接 CCAPI 的 AF-ON 使用相機公告的 `POST /shooting/control/af` start/stop；libgphoto2 USB 優先使用 runtime 的 `autofocusdrive`／`autofocuscancel` action pair，缺少時才退回確實釋放的半按流程。座標 Tap AF 與點選白平衡會先用 Canon `flipdetail` 的影像幾何資訊換算，再分別送出整數 `PUT afframeposition` 或 `POST clickwb`。介面支援英文、繁體中文，以及桌面與窄版響應式配置。正式執行路徑不使用假相機 engine；可重現的 fake 只存在測試中。

Windows x64 可直接從 Release 下載 `open-eos-control-bridge-windows-x64-X.Y.Z.exe` 並執行。檔案已包含 Python runtime、PyAV／FFmpeg 與瀏覽器控制介面；內嵌服務準備完成後會自動開啟 loopback 控制頁。使用期間請保留主控台視窗，關閉視窗即停止服務；加入 `--no-browser` 可停用自動開啟瀏覽器。無線 CCAPI 與本機 UVC／HDMI 監看不需另外安裝 Python；USB 相機控制仍需系統中有可用的 `gphoto2` engine。

wheel 仍保留作為跨平台與開發安裝方式：

```powershell
cd bridge
python -m venv .venv
.\.venv\Scripts\python.exe -m pip install -e ".[dev]"
.\.venv\Scripts\open-eos-bridge.exe
```

若要使用 USB 掃描，再以 `gphoto2 --auto-detect` 確認選用的主機端依賴可正常執行。

在 Windows 上，Bridge 會優先使用 native `gphoto2`；找不到時會自動改用 `wsl.exe --exec gphoto2`。若要使用的 WSL 2 distribution 不是預設值，可設定 `OPEN_EOS_GPHOTO2_WSL_DISTRO`。Windows USB 裝置不會直接出現在 WSL，因此主機還需要 `usbipd-win`，並把 Canon 裝置 bind／attach 到 WSL。改動系統前可先執行唯讀 doctor：

```powershell
.\scripts\windows-gphoto2-doctor.ps1
.\scripts\windows-gphoto2-doctor.ps1 -Json
```

Bridge health 會分別指出缺少 Linux distribution、WSL 內缺少 gphoto2、缺少 `usbipd-win`，或 WSL runner 已可用；doctor 只列出對應命令，不會自行安裝 distribution、driver 或 package。Microsoft 也特別說明，USB 裝置 attach 到 WSL 期間不再能由 Windows 使用，detach 後才會恢復。

主機 RAM 拍攝預設保存在各平台的使用者資料目錄：Windows 為 `%LOCALAPPDATA%\OpenEOSControl\Captures`，macOS 為 `~/Library/Application Support/OpenEOSControl/Captures`，Linux 為 `${XDG_DATA_HOME:-~/.local/share}/open-eos-control/captures`。若要改位置，可把 `OPEN_EOS_CAPTURE_DIR` 設為絕對路徑。API 與診斷不會輸出這個本機路徑，只會提供不透明的媒體 ID。

在電腦瀏覽器開啟 [http://127.0.0.1:18181/](http://127.0.0.1:18181/) 即可使用 PC 控制介面。選擇「USB 相機」會透過 `gphoto2` 掃描；選擇「無線 CCAPI」則輸入相機 origin，例如 `http://192.168.1.2:8080`，也可提供相機 Basic Auth 帳密。介面只會啟用相機有公告的操作；Bridge token 與相機密碼只留在記憶體且不會寫入診斷。語言、相機 URL 與使用者名稱可以保存在本機。

建立相機控制 session 後，可在「監看輸入」把取景畫面切換成本機 UVC 相機或 HDMI 擷取卡。瀏覽器只要求視訊權限，第一次啟用時可能顯示相機權限提示；請使用預設 loopback URL 或 HTTPS，選擇「視訊裝置」後再啟動預覽。切換來源／裝置、中斷連線或關閉頁面時都會停止所有本機 media track。由於本機視訊不含 Canon Live View 幾何資訊，座標 Tap AF、點選白平衡與對焦放大不會在此來源開放；目前 libgphoto2 焦點前後移動也仍需要相機端 Live View。實作已有自動測試，但 R6 Mark III UVC 與 HDMI 擷取卡真機驗證仍待完成。

服務預設只監聽 `127.0.0.1:18181`。Android 模擬器可在連線頁使用 `http://10.0.2.2:18181`；實體手機若要從區網連入，必須明確綁定 LAN 並設定 Bearer token：

```powershell
$env:OPEN_EOS_BRIDGE_TOKEN = "請替換成足夠長的隨機字串"
.\open-eos-control-bridge-windows-x64-X.Y.Z.exe --host 0.0.0.0 --no-browser
```

wheel 指令也可搭配相同 token，另設 `OPEN_EOS_BRIDGE_HOST=0.0.0.0`。standalone 刻意不提供 token 命令列參數，避免憑證出現在程序清單。

在 Android 或 iOS 連線頁選擇「Desktop Bridge」，輸入電腦的區網 URL 與相同 token，再掃描並選擇相機。token 只保留在 App 程序記憶體中，不會持久化，也不會出現在診斷報告。iOS 直接 USB/PTP 仍屬研究項目；目前這條 Bridge 路徑才是 iPhone／iPad 控制電腦 USB 相機的已實作方案。

USB CLI adapter 現在使用持續的 `gphoto2 --capture-movie --stdout` MJPEG 串流，提供 1-30 FPS 輸出上限；若持續命令失敗，會自動降級成最高 5 FPS 的有界逐幀 `--capture-preview`。相機控制命令執行前會關閉 movie process，下一次取幀時再自動恢復；診斷會保留實際 transport 與 fallback 原因。請求 FPS 不代表相機與 USB 一定能維持該速率。CCAPI engine 同樣提供 1-30 FPS，介面初始預設 15 FPS；HTTP 400 時會移除 `liveviewsize` 重試，JPEG 第一張遇到 HTTP 503 `Mode not supported` 時才降到 `small`，並回報實際尺寸與觀測 FPS。若 discovery 公告 Canon RTP endpoint，且 PyAV 與本機可達 IPv4 都可用，AUTO 依序使用 RTP、multipart、JPEG；每個失敗來源都會先清理，明確選 RTP 則顯示真實錯誤。FPS 在 RTP 下限制解碼後 JPEG 輸出，因 Canon start body 沒有編碼器 FPS 參數。PC 音訊只會在 SDP 公告 in-band `MP4A-LATM/48000` 時啟用；`cpresent=0`、不支援的 codec／rate、bind 或解碼失敗都會誠實顯示且不影響影像。同源 discovery、設定、拍照、快門釋放、錄影、兩種來源下以詳細 metadata 換算的 Tap AF／點選白平衡、有界 JPEG／RTP 影像與音訊解碼、媒體、驗證與能力閘門都有自動測試。2026-08-11 的 R6 Mark III 相機 Wi-Fi 驗證中，RTP 已公告但啟動被 HTTP 503 拒絕；整合後 PC engine 隨即切到 multipart、讀出完整 JPEG 並以 POST-off 停止。之後明確 JPEG 測試也成功取得 medium 完整影格。Android／iOS RTP 音訊／影像及 USB throughput 真機驗證仍待完成。

## Fake Camera Simulator

```bash
docker compose up --build
```

Simulator URL：

```text
http://localhost:18080
```

常用 endpoint：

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

Android 必跑的裝置流程會使用僅供測試的 reset／state／mode endpoint，逐項確認正式 UI 操作確實抵達 backend。Simulator preset 涵蓋 Live View、曝光、拍照／錄影、Tap AF、點選白平衡、AF-ON、半按快門、焦點驅動、Bulb、媒體預覽與刪除；HTTP preset 則連到同一服務的 Canon discovery 與版本化 endpoint，驗證 direct CCAPI、JPEG 與 event polling 沒有繞進測試捷徑。這些可重現路徑不能取代 R6 Mark III 真機驗證紀錄。

## Roadmap

近期先按 [Android 首次封測計畫](docs/android-play-readiness.zh-TW.md)驗收連線、拍攝、找到新照片並保存原檔。這條流程不必登入，也不必安裝其他 App。

[攝影流程](docs/photography-workflow.zh-TW.md)另列可選功能：將同一張照片交給 Serein 編修、從 Guzzzi 開啟原作或用授權參考圖「照著拍」。已實作與已驗收範圍見[功能現況](docs/feature-status.md)。

- 以 Android 新增的第一畫面時限及封包／access unit／keyframe 診斷，重新驗證 R6 Mark III 現已公告的 RTP H.264 路徑；RTP 未 ready 時沿用另一個完整公告的 Live View 來源。
- 在 R6 Mark III 真機驗證已實作的 Android USB/PTP 標準路徑、Canon EOS 相機時鐘同步、主機 RAM JPEG／RAW 傳輸與記憶卡拍攝，以及遠端快門、曝光、色彩、包圍曝光、錄影、進階設定、焦點移動與 Live View；後續只加入有可靠依據的其他專有設定或 Touch AF 命令。
- 在 R6 Mark III 完成已實作 PC CCAPI、Android-to-Desktop-Bridge、持續 gphoto2 USB 預覽與 USB PC 控制介面的真機驗證，並保留 Canon EDSDK 作為使用者自行安裝的 optional adapter。
- 以實體 iPhone 與 R6 Mark III 驗證已實作的 iOS SwiftUI CCAPI App、相機有公告時的 RTP，以及 Wi-Fi／行動網路共存；iOS USB/PTP 先列為研究線。

## 真機證據

Android、iOS 與 PC 都能在 App 內建立本次連線的真機確認紀錄，診斷報告也可以交給 repository 內的 R6 Mark III 嚴格 verifier。過期、集合不一致、證據截斷或含敏感資訊的報告會被拒絕；必要能力只有在相機公告且本次工作階段確實成功時才會通過。相機端實體結果仍必須由操作人員明確確認。完整流程與可審核的 Markdown／JSON 輸出請見[真機驗證](docs/device-validation.zh-TW.md)。

功能是否真正完成以 [docs/feature-status.md](docs/feature-status.md) 為準；架構與後續路線請看 [docs/architecture.md](docs/architecture.md)、[docs/control-transports.md](docs/control-transports.md)、[docs/android-usb-ptp.md](docs/android-usb-ptp.md)、[docs/desktop-bridge-protocol.md](docs/desktop-bridge-protocol.md)、[docs/ios-ccapi.md](docs/ios-ccapi.md)、[docs/device-validation.zh-TW.md](docs/device-validation.zh-TW.md) 與 [docs/reference-projects.md](docs/reference-projects.md)。

## 授權

Open EOS Control 使用 [Apache License 2.0](LICENSE) 授權。

Open EOS Control 與 Canon 無關，也未受 Canon 認可。Canon 與 EOS 是其各自權利人的商標。
