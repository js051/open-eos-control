# Android：普通 APK、日期篩選與原檔保存

此工具驗證一件事：從普通 App 打開系統 CreateDocument，下載一張合成 JPEG；原檔尚在傳輸時用螢幕鍵盤改日期，把該照片從相簿結果排除。按下套用後，同一筆傳輸須仍在進行；明確放行後，只能有一次原檔請求、一筆正確的完成紀錄，目的文件的內容必須與參考 JPEG 完全相同。

這是從封存的 [#223](https://github.com/js051/open-eos-control/pull/223) 接回的外部 driver，不使用 instrumentation、測試標籤或真相機。[#244](https://github.com/js051/open-eos-control/issues/244) 追蹤普通 App 的實際驗收。宿主測試通過、建好 APK 和最後裝置旅程通過是三種不同結果。

## 建立候選

從乾淨的固定提交、repo 根目錄執行。需要專案 Android SDK／JDK、Python 3.12+、當前 simulator 依賴，以及 SDK build-tools 的 aapt、apksigner 和 platform-tools 的 adb。共用建置機先確認其他專案已釋放建置與裝置時段。將 SDK、Gradle、AVD、暫存與證據放在容量足夠的資料磁碟；證據目錄必須在 Git 工作樹外，且每次使用新目錄。

以下為 PowerShell 範例；先將 Android 工具加入 PATH，並設定 OPEN_EOS_PRIVATE_VALIDATION 指向私有輸出根目錄。不要注入正式或 Preview 簽章。

```powershell
$sha = git rev-parse HEAD
$run = [guid]::NewGuid().ToString('N')
$avd = "OpenEOSMediaAcceptance$run"
$private = Join-Path $env:OPEN_EOS_PRIVATE_VALIDATION $run
$build = Join-Path $private 'build'
python -m scripts.validation.android_normal_app_build --source-commit $sha --output-dir $build --apksigner (Get-Command apksigner.bat).Source
```

工具以 Gradle 建置隔離套件 dev.openeos.control.debug；從指定 Git commit 讀取 tree、versionName、versionCode，並記錄 APK、簽章指紋、模擬器、參考原檔與建置輸入。這是本機建置回執，不是 GitHub Release 出處。原碼或建置身分不合，不得用舊收據或其他 APK 替代。

## 在專用模擬器驗收

1. 用已安裝的 API 36 x86_64 映像建立一個**全新**的 AVD，名稱必須為上方的 $avd，不使用已有裝置、不覆寫舊 AVD。設定英文、一般動畫倍率 1、螢幕鍵盤可見、hw.keyboard=no。正常開機（不載入快照），確認 Downloads 為空。沒有已授權的虛擬化環境時就停在此步，不改 KVM／主機權限。
2. 用 adb devices -l 找出該 AVD 的 emulator 序號；先用 adb -s SERIAL emu avd name 核對。不要選用實體手機或其他專案的 AVD。工具會再核對名稱、連線 transport ID、API level、套件與目的地，後續所有裝置操作使用該 transport，不使用 adb 的預設裝置。
3. 執行下列命令，將 SERIAL 替換為上一步核對的值。工具只會在目標上安裝全新隔離 APK，不覆蓋舊 App。它自行在 loopback 隨機可用埠啟動合成相機並負責關閉，不要另開伺服器。

```powershell
python -m scripts.validation.android_normal_app_acceptance --source-commit $sha --avd-name $avd --serial SERIAL --identity (Join-Path $build 'identity.json') --expected-original (Join-Path $build 'expected-original.jpg') --apk android/app/build/outputs/apk/debug/app-debug.apk --output-dir (Join-Path $private 'journey') --apksigner (Get-Command apksigner.bat).Source
```

4. 保留 journey/result.json，核對 before-apply.png、after-apply.png 與 ime-journey.mp4：套用前確有鍵盤和可點的按鈕，套用後鍵盤與對話框消失。關閉／清理時只操作本次建立的 AVD。截圖、系統日誌、目的文件、URI grants 和裝置資料皆屬私有證據，勿提交。

退出碼 0 是自動觀察通過，人工畫面核對仍獨立；1 是觀察到違反條件；2 是缺少前提或觀察不足。未知的系統選檔器格式、看不到實際鍵盤、目的文件無法綁定、資料不完整都不能算通過。採用上限不變的合成阻塞，不從一次成功推定原崩潰根因、無限期續傳或實體記憶卡穩定。

API 36 新 AVD 的動畫設定可能回報 null。只在已確認名稱的專用 AVD 上，將 global 的 window_animation_scale、transition_animation_scale 和 animator_duration_scale 明確設為 1.0；不要改動日常手機。

## API 36 進度（2027-01-01 UTC）

受驗 App 來源 `f6aa58c41bf248087fc6e6e9b732d710cd08ecba`，一般 debug APK 0.13.0 (29)，SHA-256 `8b37affed9448a989ae2c054cee19d92c5cfb67eb83aa8257fedfcd25b164ebb`。這是本機合成相機的排錯紀錄，不是發行檔或真機驗收。

- 原先單張詳細資料只展開到評分區，另存按鈕在可視範圍外。調整後從同一 JPEG 的預覽開啟操作面板，可直接另存。系統選檔器同時有多個 Downloads；只點抽屜內的根目錄，待抽屜關閉，再核對路徑和檔名。
- 專用模擬器上以相同 APK 重新安裝排錯，確認系統選檔、原檔開始傳輸，以及關閉單張預覽後，相簿仍有該檔的下載狀態。開啟日期篩選前，座標已超過 5 秒的有效期，工具停止操作、撤銷合成傳輸；Downloads 未留下檔案。結果 **NOT EXERCISED**。當次工具 SHA-256 `30f49eba0d5b8afeddb2399178d8d815bfdb3ac524781addef026795951787bc`。
- 後續只以留存畫面和宿主測試核對座標過期處理：從讀到階層開始計時，逾時捨棄整份取樣；在原操作期限內最多補讀一次，重新核對視窗、鍵盤和目標。點「儲存」前再核對路徑與檔名，點「套用」前再核對兩個日期。不重送拍攝、儲存或套用。

### #258：普通 APK 已開啟鍵盤，尚未套用日期

以 [#258](https://github.com/js051/open-eos-control/pull/258) 的 `cf9736c8319f23a64b256d088a8155440d5a0111` 重新建置隔離 debug APK（SHA-256 `84b2a216b17dafc2fc5c11b60b81ad2401d416b10c204bc10abd19ba0e16bc85`），安裝後核對雜湊。全新 API 36、16 KB、411 dp、英文與一般動畫。合成相機拍攝一次、預覽、選擇 Downloads、傳輸中關閉預覽，均已走到。日期視窗開啟後第一欄輸入成功，第二欄尚未點擊。工具認為整個對話框被鍵盤遮住而停止，**NOT EXERCISED**。原檔傳輸取消時服務端只送出 93 / 17687 bytes，Downloads 為空。這不是保存成功或 App 崩潰的證據。

同次取樣的截圖可見第二欄，真正被擋住的是「套用」。依 [Android 輸入法 Insets](https://developer.android.com/reference/android/inputmethodservice/InputMethodService.Insets) 和 [Android 16 WindowState](https://github.com/aosp-mirror/platform_frameworks_base/blob/android16-release/services/core/java/com/android/server/wm/WindowState.java#L3132-L3136)，可見範圍從輸入法視窗頂端算起，觸控區則已轉為顯示座標。工具只在單一、已穩定且貼齊底邊的全寬觸控區與內容、可見邊界都吻合時才排除透明區域；資訊不完整時仍以整個視窗避讓。

離線回放時，視窗頂端 128 加上內距 1389 等於觸控區上緣 1517；第二欄下緣 1507 可操作，「套用」仍不可點。這些是該樣本的座標，不是工具常數。下次裝置驗收要核對第二欄輸入、在鍵盤仍開啟時捲到並點擊「套用」、篩掉該照片後傳輸仍在，且放行後只有一次原檔請求，完成紀錄、指定文件 URI 和完整內容相符。離線回放不代替裝置結果。

## 普通 APK 實跑（2026-11-29，台灣時間）

Windows、API 36 x86_64、普通 debug APK 0.13.0 (29)，產品來源 1dc1658c；本機 SHA-256 為 e4294b582a84677411db456882321e7bc21352c61179b1eb8b8ace5cf4949ce7，不是公開安裝包。實際從連線頁接通合成 CCAPI 相機，單次拍照、打開相簿、預覽同一張 JPEG，再從該照片的操作清單捲動並開啟系統 CreateDocument。已觀察到系統 picker 的 activity 與 intent，尚未確認選到 Downloads 或寫入任何檔案。

本輪終態仍是 NOT EXERCISED：driver 無法唯一辨識 API 36 選檔器流程中的視窗 frame，故在操作系統選檔器前停止。後續先比對同一次取樣的 focused window、IME 與可互動區，不以螢幕尺寸代替。未驗部分是實際選檔、原檔暫停期間以螢幕鍵盤套用日期、原連線持續傳輸、寫出後的 URI 與內容驗證；本次亦非 R6 Mark III 實機結果。

後續離線回放：上述 AVD 留存的視窗列表在最後一個視窗之後另有系統摘要，摘要內重列了其他 frame。依各節的縮排邊界解析後，12 個視窗均能讀出自己的 frame。這不是先前中止瞬間的樣本，不能證明當時是同一個原因。下次若系統選檔階段拒絕幾何資料，請在私有輸出查看 `rejected-picker-geometry.json`：它保留第一次被拒絕的原始視窗取樣與當時讀到的 IME 顯示旗標，不包含輸入法文字。不要將該檔上傳公開 repo。
