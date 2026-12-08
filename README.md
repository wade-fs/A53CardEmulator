# PixelCardEmulator (A53CardEmulator)

正體中文 | [English](README-en_US.md) | [简体中文](README-zh_CN.md)

> 一款**免 Root、真正能在 Pixel 與 Samsung A53 手機上使用**的 NFC 卡片模擬器。

[![Android](https://img.shields.io/badge/Android-15%2B%20(API%2035%2B)-3DDC84?logo=android&logoColor=white)](https://developer.android.com)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.x-7F52FF?logo=kotlin&logoColor=white)](https://kotlinlang.org)
[![Root Not Required](https://img.shields.io/badge/Root-Not%20Required-success)](#設定)

**PixelCardEmulator（A53CardEmulator 分支）** 可在 Google Pixel、Samsung Galaxy A53（`SM-A5360`）及部分其他裝置上無需 Root 即可模擬 NFC-A（ISO 14443-A）卡片識別碼（UID），突破了 Android 對 HCE 隨機 UID 策略的限制，並針對台灣／亞太區三星機型預設將 NFC-A 導向 eSE 安全元件的問題提供主機路由繞過方案。

## 功能特性

- **免 Root 權限**：可透過 Shizuku、本機無線偵錯或電腦 ADB 一次性授予 `WRITE_SECURE_SETTINGS` 權限。
- **雙重模擬後端**：
  - **廠商擴充（Android 15+）**：使用系統平台的 `NfcOemExtension.emulateNfcTechnologyATag`。
  - **原始 NCI 備用方案**：透過廠商 NCI 指令直接與 NFC 控制器通訊，並自動進行參數快照與還原。
- **Samsung 主機路由與射頻設定檔（本分支新增）**：
  - **繞過 eSE（`0x82`）導向主機（`0x00`）**：啟用卡片時透過 `NfcOemExtension.overwriteRoutingTable`（或原始 NCI 路由指令）將 `TECHNOLOGY_A` / `PROTOCOL_ISO_DEP` 暫時導向主機，停用後自動還原完整路由表（不影響日常 Google Pay）。
  - **每張卡片獨立射頻設定檔**：支援 `自動（裝置預設）`、`Samsung 主機 Type-4A (SAK 20, CTRL 01)`、`MIFARE Classic 1K / 4K`、`精簡 / Pixel (SAK 00)`、`標準 ISO-DEP Type 4A`、`僅寫入 UID（原始 NCI）`，以及自訂 `SDD / CFG / SAK / RATS` 暫存器數值。
- **UID 支援與編輯**：支援 4、7、10 位元組的 NFC-A UID，支援掃描讀卡、手動輸入十六進位 UID、一鍵反轉位元組順序、設定預設卡片及遮罩隱藏 UID。
- **掃描診斷與 MIFARE 磁區檢查（本分支新增）**：
  - 掃描實體卡片時同步顯示 `ATQA`、`SAK` 與技術類型，並可一鍵套用為自訂參數；支援 MIFARE Classic 唯讀磁區檢查，快速判斷原卡是否僅驗證 UID。
  - 內建 **NFC 控制器診斷**（`CORE_GET_CONFIG` 與即時路由表查詢），無須第二支手機即可確認晶片內的即時 `LA_NFCID1` 與 `SAK`。
- **卡片清單操作**：每張卡片提供 `⋮` 選單按鈕（預設／編輯／刪除）與左滑手勢，並支援 Android 快速設定磁貼直接切換啟用／停用。
- **多語系與 Material 3 Expressive 介面**：完整支援正體中文（`zh-Hant`）、英文與簡體中文，具備動態取色、流暢轉場動畫與觸覺回饋。

## 示範截圖

以下截圖來自 Android 模擬器；編輯頁使用的是不關聯真實卡片的範例 UID：`04 A1 B2 C3`。

<table>
  <tr>
    <td align="center">
      <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/1.png" alt="卡片清單" width="240">
      <br>
      <sub>已儲存範例卡片的清單</sub>
    </td>
    <td align="center">
      <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/2.png" alt="新增卡片與 UID 編輯" width="240">
      <br>
      <sub>新增卡片並編輯範例 UID</sub>
    </td>
  </tr>
</table>

## 系統需求

- **裝置**：執行 **Android 15+** 的 Google Pixel（或透過原始 NCI 支援的 Samsung、OnePlus、Sony 等相容裝置；已在 `SM-A5360` Android 16 實測）。
- **權限**：`android.permission.WRITE_SECURE_SETTINGS`（透過以下任一方式授予一次）。

## 設定

1. 安裝 APK。
2. 開啟應用程式，選擇一種權限設定方式：
   - **Shizuku**：啟動 Shizuku，點一下「透過 Shizuku 授權」，然後允許請求。
   - **無線偵錯**：點一下「透過無線偵錯授權」，在開發人員選項中開啟「無線偵錯」→「使用配對碼配對裝置」，再於設定通知中輸入配對碼。
   - **電腦 ADB**：執行：
   ```bash
   adb shell pm grant io.github.realtvop.pixelcardemulator android.permission.WRITE_SECURE_SETTINGS
   ```
3. 開啟 NFC，打開應用程式，掃描或新增卡片，點一下卡片即可啟用。

## 使用限制

- **僅限 UID**：僅模擬 ISO 14443-A 的 UID（`NFCID1`）與防碰撞射頻參數。**不**模擬加密的卡片資料或磁區內容（例如 MIFARE Classic 磁區資料、DESFire 加密或銀行支付卡）。
- **僅限授權使用**：請僅用於自己擁有或已獲明確授權測試的卡片與門禁系統。
- **僅於本機處理**：網路權限僅用於權限設定時連線同一裝置上的 Android 無線 ADB 服務。從 GitHub Releases 下載的 APK 還會每天最多向 GitHub 查詢一次最新版本以顯示更新橫幅；F-Droid 版與自行建置的 APK 不會連線檢查。應用程式不會上傳卡片 UID，也不包含分析或遙測功能。
- **原始 NCI 安全機制**：原始 NCI 模式會暫時修改 NFC 控制器參數，並在停用或重新啟動時自動還原快照。
- **主動授予權限**：只有在使用者明確選擇 Shizuku、無線偵錯或電腦 ADB 設定後，才會授予 `WRITE_SECURE_SETTINGS` 權限。

## 建置

```bash
./gradlew assembleDebug
```

## F-Droid 與簽章發布建置

F-Droid 的商店文案、更新日誌與模擬器截圖位於 [`fastlane/metadata/android/`](fastlane/metadata/android/)。[F-Droid 建置 workflow](.github/workflows/fdroid.yml) 會使用 F-Droid buildserver 容器驗證原始碼建置，並由 F-Droid 使用自己的金鑰簽署 APK（[`.github/fdroid/metadata.yml.in`](.github/fdroid/metadata.yml.in) 會傳入 `-PallowUnsignedRelease=true`）。

### 簽章發布建置

準備本機發布建置時，可建立本機金鑰庫與簽章設定檔：

```bash
./scripts/prepare-signing.sh
./gradlew assembleRelease
```

請妥善保管 `release-keystore.jks` 與 `keystore.properties`，切勿提交至版本庫。若要使用 GitHub Actions 發布 workflow，請設定以下 Secrets：

- `ANDROID_KEYSTORE_BASE64`：`release-keystore.jks` 的 base64 編碼內容
- `ANDROID_KEYSTORE_PASSWORD`
- `ANDROID_KEY_ALIAS`
- `ANDROID_KEY_PASSWORD`

推送例如 `v0.1` 的 tag 後，workflow 會建置已簽章 APK 並建立附帶 APK 的 GitHub Draft Release（建置時會帶入 `-PgithubUpdateCheck=true` 開啟應用內更新橫幅）。

## 授權條款

採用 [Apache License 2.0](LICENSE) 授權。
