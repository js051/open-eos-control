# Android：核對與分批交接原檔

[Camera Import V1](../../contracts/camera-import/v1/README.zh-TW.md) 的 artifact 1.1.0、wire 1.0、輸入 Intent、唯讀 URI 順序與回執格式均不變。以下為開發中的 Android 交接行為，不是發版或實機認證。

## 選片到返回

- 未安裝相容接收端不讀取原檔。即使離線或取消，仍能使用原本的拍攝、瀏覽、另存和本機清單。
- **相機相簿**：同一連線下只記住最近 100 個成功寫入相簿或所選文件的照片參照。來源識別、卡槽、目錄、檔名、時間和已知長度吻合時，讓人決定是否改用已存版本；不是靠這些欄位判定重複。每次重新讀取手機副本均核對原始長度與完整 SHA-256。不符或授權過期就停止，不自動改抓相機。換連線清掉這些比對參照。
- **本次已存 JPEG**：獨立保留這次執行期間最近 100 張 Gallery JPEG，即使斷線仍能選取、查核及傳送。清除清單不刪檔。這不是持久的手機相簿或相機項目上限。
- 每批最多 100 個原檔，限制暫時唯讀授權數量；接收端可宣告更小的上限。確認各批、僅部分可送及既有副本。顯示檔名相同時，傳送前顯示原選取序號、可用資料夾和拍攝時間。略過項目及失敗重試沿用原序號；不顯示內部識別碼。
- 先看完整選取，再按容量及格式分批。只在已知卡槽、目錄、完整時間及檔名主體均一致，且恰有一張 RAW 和一張 JPEG 時才保留配對。卡槽不是實體卡的永久識別。三個候選拆成兩批時，前兩個不會因為剛好同批就變成配對。只重試其中一張時不附配對提示，不重送已成功的另一張。
- 先核對已知大小，為其他項目與系統保留空間（64 MiB）。大小未知時逐筆核對並限制寫入；無法證明符合接收端明訂位元組上限的項目不送出。原檔 HTTP 部分回應、空檔、長度不符或無效回執不能當作成功。橋接器對播放器提供的合法 Range 不受影響。
- 回執須完整覆蓋同一工作階段，並核對已匯入／已存在的長度與 SHA-256。只提供確認失敗項目的重試；取消或結果不明不自動重送。以媒體 ID 對應，不依賴回執順序。
- 交接後若 Android 回收背景程序，但保留原任務並交回結果，只從系統保存狀態取回隨機工作階段 ID 與交接清單摘要。以仍在私有暫存、未過期且摘要相符的清單重建核對依據，顯示該批結果。無法核對時請先到接收端確認；不重新啟動匯入、不自動接續下一批、不在保存狀態留存授權 URI，也不跨程序恢復相機連線。

## Optional Android receiver profile v1

This is a separate, local Android **activity metadata** convention. It does not add a field to the strict Camera Import wire format. A receiver can declare this on the exported activity that resolves the existing package-scoped import action and MIME type:

```xml
<meta-data android:name="dev.openeos.camera_import.capabilities.v1"
    android:value="formats=jpeg,cr2,cr3;editable=jpeg;maxItems=2;maxBytes=104857600" />
```

- Required: `formats` (comma-separated subset of `jpeg,cr2,cr3,heif`) and positive integer `maxItems`. Optional: `editable` (subset of formats) and positive `maxBytes` (total originals per batch, not a storage guarantee). No extra keys, repeated fields or whitespace. At most 512 characters.
- Invalid declaration: do not stage. Absent declaration: legacy JPEG/CR2/CR3 candidates only, no claim of editing support or receiver limits. The receiver remains authoritative. This metadata does not grant access, install a provider or imply endorsement.
- This profile is implemented by the public test receiver. Production receiver adoption is not assumed.

## 驗收範圍

- 雙卡同名與配對：API 34 AVD 合成兩個來源，第二張失敗後畫面只列出原序號 2 和第二張卡的資料夾。另讀回實際產生的唯讀交接清單：唯一 RAW＋JPEG 同批才有相同的兩項配對提示；單項重試、原有三個候選但本批只有兩個時均不附提示。此測試未使用實體雙卡或 RAW 顯影端。

- 2026-12-29：Android JVM 測試涵蓋來源分隔、成對分批、格式與大小、失敗重試、同一目的地被替換、未知大小及保留空間。橋接器測試重現並修正上游 HTTP 206 被當成完整 200 的情形，並驗證原有 Range。
- API 34 AVD 與不同 UID 的測試接收端：已存 JPEG 在斷線後仍可交接；連線中從相機清單確認使用已存檔，原檔 GET 總次數維持 1；倒序回執只重試失敗的原檔；Activity 重建不重發。另驗繁中／英文及放大文字下的長清單選取位置。使用合成資料，不上傳照片。
- **兩個 App，仍是合成相機**：API 34 上用開發版與另行安裝的相容接收端，透過相機模擬器拍攝一張 JPEG，預覽未抓原檔，存到手機後選擇已存副本，接收端匯入一張。將該張曝光調至 +1.50 EV、返回後再交接同一項目，接收端識別重複，圖庫仍為一張，重新開啟仍是 +1.50 EV。兩次回執分別為匯入 1、重複 1；原檔總 GET 1 次，手機原檔 SHA-256 未變。此輪在大圖返回修正之前進行；大圖返回由個別介面測試驗證。
- **另測背景程序回收**：API 34 AVD、合成 JPEG 與實際接收 App。停在接收端匯入確認頁，僅以 Android `am kill` 回收背景傳送端，確認原程序消失，再確認匯入並返回原任務。修正前接收端已匯入但相機 App 僅顯示中斷；修正後交接同一張，接收端與新程序均顯示已匯入 0、已存在 1。返回不重抓原檔，僅清除該次暫存。
- 未據此宣稱 RAW 可編修、實機或完整社群旅程通過。強制停止 App、移除任務、外部文件供應者和實體相機須分別保留證據。
