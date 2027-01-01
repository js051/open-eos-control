# 相機支援與相容性摘要

[English](compatibility-reports.md) | [攝影流程](photography-workflow.zh-TW.md)

相機能連線，不代表能取景或控制快門。[#256](https://github.com/js051/open-eos-control/issues/256) 是 USB 辨識的案例。求助不必公開發文、附圖或貼出 Debug 紀錄。

## Android 入口

未連線時點「支援與隱私」，或從「攝影工具 → Open EOS Control 支援」進入。連線失敗時和 Debug 頁也可選「回報相機問題」。關閉工作坊整合仍可查閱支援與隱私。相機控制不需要網站帳號。

| 需求 | 去哪裡 |
| --- | --- |
| 私人求助 | [聯絡客服](https://guzzzi.com/contact?from=software%3Aopen-eos-control&intent=support)，或寄信到 [support@guzzzi.com](mailto:support@guzzzi.com)。站內私人訊息可能要求驗證信箱；直接寄信不用建立網站帳號。 |
| 查詢問題或提出建議 | [Android 公開回饋](https://guzzzi.com/feedback?product=open-eos-control&platform=android) 是清單。要公開發文時另行選擇分類及確認內容，請勿貼出私人資料。涉及違規內容請在原社群檢舉。 |
| 資料使用與刪除 | [Open EOS Control 隱私權政策](https://guzzzi.com/privacy/open-eos-control)、[Guzzzi 帳號刪除說明](https://guzzzi.com/privacy#account-deletion)。刪除網站帳號、清除 App 紀錄及刪除相機檔案是不同操作。 |

網頁只帶固定路由欄位，不含使用者帳號、訊息、照片、EXIF、憑證或診斷摘要。無法開啟時顯示可選取的網址和客服信箱。GitHub 議題連結只開啟公開索引，不預填標題或內容。開啟瀏覽器或分享選單不代表送件成功。

## 另外分享技術摘要

選擇問題類別後點「查看技術摘要」。只有展開後才有「分享摘要」，由使用者在系統選單選擇收件方。切換問題類別後需重新查看。資料在開啟頁面時固定，切換連線後要取得新資料請關閉重開。取消不自動複製或上傳，不會替使用者重試連線或操作相機。

本機只取限定欄位，不從完整診斷刪字拼成摘要。不收序號、自訂裝置名稱、位置、網路位址、帳密、檔名、影像、完整命令內容或任意錯誤訊息。預覽、模擬和未連線分開標示；未知資訊不推測。應用程式支援、本次操作證據和機型實測是三個不同層次。

### 摘要格式與接收規則

[JSON Schema](../contracts/compatibility-report/v1/summary.schema.json) 和[合成測資](../contracts/compatibility-report/v1/examples.json) 定義 `open-eos.compatibility/1`。這是去識別的技術摘要，並非送件授權、案件本體或相容性認證。不要把分享標題當作解析依據。

| 狀態 | 可用證據 |
| --- | --- |
| 所有摘要 | `platform`、`session`、`feature`，以及格式可辨識的 `appVersion`。預覽和模擬紀錄不得計入實機統計。 |
| 連線失敗 | 只在未連線且選擇「連線」時附上最近一次仍顯示的 `attempt` 和 `failure` 列舉；桌面橋接另有 `cameraViaBridge`。不推測機型。 |
| 已連線 | 有資料才附上 `model`、`deviceVersion`、`transport`、`offered` 與 `observed`。裝置版本保留原有數字前綴，不擅自推論韌體。後兩者分別表示 App 宣告支援與本次工作階段有操作證據。 |
| USB | `extension` 是機身原值；`remoteGate` 分辨未辨識、缺指令、準備未確認、已準備。只列出允許的 `operations`；`truncated` 指上游證據可能不完整，缺一項不能斷定不支援。 |

接收端依版本選擇規格，拒絕未知欄位、重複鍵、超限資料和跨狀態混用，不保存遭拒的原文。以測資中每一筆的 `summary` 作為輸入，驗證結果必須等於 `valid`。合成測資不代表任何機型已通過驗收。

## 驗收範圍

- App：核對中英文固定網址、無瀏覽器退路、離線摘要、切換分類與取消、連線失敗後不沿用舊相機資料。檢查實際分享內容與預覽一致，不傳 URI 或檔案授權。
- 網站：另驗開新表單、登入後返回是否保留產品、平台與分類，以及公開同意和私人訊息。App 不維護第二套帳號、送件佇列或案件狀態。
- 相機：以實體機身分別驗證 USB 辨識、取景、停止與返回機身控制。保留報告中原始擴充識別，不能以單一識別、模擬器或 CI 宣稱整個機型可用。
