# 5G 手機「設定地雷」的普適化處理

> 起因：mobile01 有人回報「休眠後斷線」＋「另一個問題」，並截了四張 HyperOS 設定畫面。
> 本文把「哪些設定真的有關／哪些能由 App 代改／哪些只能教」切開，並提出一套
> 不依賴品牌路徑的通用做法。實測機：Xiaomi 2412DPC0AG / HyperOS 2.0 / Android 15。

---

## 0. 結論先講

1. **四張截圖裡只有兩個開關對本 App 有實質影響**：`省電策略＝無限制`、`行動數據連線一律保持啟用`。
   其餘（網路類型選擇、低溫超級續航、Wi-Fi 掃描調節、網路共用硬體加速…）與 SOCKS5 代理無關。
2. **「省電策略」不需要教學**：它其實就是標準的 Doze 白名單，App 現有的
   `ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` 按下去就等於設好了 —— 已在實機驗證。
3. **真正無法程式化的只有「背景自啟動」與「5G 智慧省電」**，這兩項也不該用「品牌路徑清單」教
   （三個月就過期），應該用 **候選 Intent 鏈 + 設定搜尋關鍵字**。
4. **不要叫使用者把 5G 改成 4G。** 那只是降速，且 `preferred_network_mode` 寫不進去（實測無效）。
   5G 帶來的問題（NR attach/detach → 介面/IP 變動）是 **App 要處理的**，不是使用者要設定的。

---

## 1. 四張截圖逐項判讀

| # | 畫面 / 項目 | 對本 App | 判斷理由 |
|---|---|---|---|
| 1 | **電量詳情 → 省電策略：無限制** | 🔴 **關鍵** | 唯一決定「螢幕關閉後代理會不會被殺」的開關。**可自動化**（見 §2） |
| 2 | 網路類型選擇 → 5G 網路優先 | 🟡 間接 | 不改它。但要知道：`5G優先 ≠ 現在是 5G`。實測 `preferred_network_mode=33`（含 NR），而 `getRilDataRadioTechnology=14(LTE)`、`isNrAvailable=true / isEnDcAvailable=true` → **NSA 錨定在 LTE，資料 RAT 回報 LTE**。NR 進出場會讓蜂巢介面在 `ccmni1`↔`ccmni2` 之間換、可能換 IP → `bindSocket()` 綁的 `Network` 物件失效，必須重建 |
| 3 | 更多電池功能 → **5G 智慧省電（關）** | 🔴 **關鍵** | 閒置時把 NR 降回 LTE／進低功耗 = 主動製造 attach 變化。實測 key：`Settings.System.power_center_5g_save_mode=0`。**只能偵測、不能代改**（廠商私有 key） |
| 4 | 更多電池功能 → 低溫超級續航（開） | ⚪ 無關 | 只在低溫時限制效能。大量並發時會壓 CPU 頻率，但屬「慢」不屬「斷」 |
| 5 | 更多電池功能 → 鎖螢幕後清理記憶體 | 🟡 次要 | 前景服務通常不在 LMK 管轄內，但 MIUI 有時會殺。建議設「從不」，無法代改 |
| 6 | 開發人員選項 → **行動數據連線一律保持啟用（開）** | 🔴 **關鍵** | 手機連著 Wi-Fi 時，若蜂巢被釋放，會出現「`bindSocket` 成功、握手成功、資料不回」—— 這正是 Issue #8 的形狀。實測 `Settings.Global.mobile_data_always_on=1`。**可讀，可用 shell/OmniADB 寫入** |
| 7 | 開發人員選項 → 啟用 Wi-Fi 詳細記錄／掃描調節／隨機 MAC／Wi-Fi 直連 | ⚪ 無關 | 與蜂巢出口無關 |
| 8 | 開發人員選項 → **網路共用硬體加速（關）** | ⚪ **無關，且要主動澄清** | 它只把熱點的 NAT 卸載到 Wi-Fi 晶片。本 App 是「手機自己當 TCP 端點」，流量不經熱點轉發 → 這個開關無論開關都不影響代理。這正好是產品定位的證明 |
| 9 | 開發人員選項 → 網路下載頻寬限制率／藍牙 page scan | ⚪ 無關 | — |

### 對「後面他說的那個問題」的推論

在沒有原句的情況下，能從這四張截圖解釋的只有兩條路徑：

- **`5G 智慧省電` 開著** → NR 週期性降級 → 介面/IP 變 → 綁定的 `Network` 失效 → 表現成「用一陣子就卡住／要重開」。
- **`行動數據一律保持啟用` 關著 + 手機連著 Wi-Fi** → 蜂巢 PDN 被釋放 → `bindSocket` 仍成功但資料不出 → 表現成「連得上但沒東西」。

兩者都不是「調設定」能根治的：設定只能降低發生率，**App 必須在 `onLost` / `onCapabilitiesChanged` 時自己重建**。
若他的症狀是「速度掉」而非「斷」，那是另一條線（見 `stall-research-2026-12-10.md`），與這四張截圖無關。

---

## 2. 可自動化矩陣

| 設定 | 讀取 | 寫入 | 手段 | 現況 |
|---|---|---|---|---|
| 省電策略＝無限制（Doze 白名單） | ✅ `isIgnoringBatteryOptimizations` | ✅ | `ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | **已做，實測生效**：`dumpsys deviceidle whitelist` 可見 `user,com.tokyoxpa3.androidproxy`。MIUI 的「無限制」就是寫進這張標準白名單 → 不需要照網路教學點四層選單 |
| 行動數據一律保持啟用 | ✅ `Settings.Global.mobile_data_always_on` | ⚠️ 需 `WRITE_SECURE_SETTINGS` | 目前只偵測（`EnvCheck`），未代寫 | **偵測已做**；代寫留給 OmniADB-Host 的 `grant_secure` |
| 5G 智慧省電 | ✅ `Settings.System.power_center_5g_save_mode` | ❌ 不建議 | 廠商私有 key，跨版本改名 | **偵測已做**，只提示 |
| 背景自啟動 | ❌ 無公開 API（MIUI 是私有 AppOp） | ❌ | 只能 deep link 到管理頁 | **候選鏈已做**（`SettingsDeepLink.autoStart`） |
| 網路類型（5G/4G） | ✅ `Settings.Global.preferred_network_mode` | ❌ 實測寫入無效 | — | 不要碰 |
| Private DNS（DoT） | ✅ `Settings.Global.private_dns_mode` | ⚠️ 可寫但不該自動改 | 與 Tailscale MagicDNS 衝突會讓整機 DNS 掛（`PrivateDnsBroken`） | **偵測已做**，嚴格模式才警告 |
| 目前 RAT（5G/LTE） | ⚠️ 需 `READ_PHONE_STATE` | — | `TelephonyManager.getDataNetworkType()` | 不做（權限成本），改用「介面名 + IP + validated」表達 |
| 行動網路出口（介面/IP/validated） | ✅ 免權限 | — | `ConnectivityManager.allNetworks` + `LinkProperties` | **已做** |

**原則：能代改的就代改，需要額外權限的做成「一鍵跳轉 + 回來後自動複驗」，純私有的只做偵測與提示。**

---

## 3. 三層架構（這是「普適性」的答案）

### L1 — App 自己做完（使用者不進設定）

- 電池白名單（既有）
- 前景服務 + `PARTIAL_WAKE_LOCK`（既有）
- 開機／更新後還原（既有）
- **新增：環境檢查頁**（唯讀探測，全部用公開 API）
  - Doze 白名單 / 目前是否 Doze
  - 蜂巢 `Network` 是否存在、`INTERNET`+`VALIDATED`、介面名與 IP（`LinkProperties`，免權限）
  - `mobile_data_always_on`、`private_dns_mode`、`power_center_5g_save_mode`（讀不到就顯示「未知」，不要當失敗）
  - 前景服務是否在跑、WakeLock 是否持有
- **新增：`Network` 生命週期處理** —— `onLost` / `onCapabilitiesChanged` 時主動重建出口，
  這是把「使用者要去關 5G 智慧省電」變成「App 自己扛」的關鍵。

### L2 — 候選 Intent 鏈（不寫死品牌，永遠有保底）

「廠商不同、版本不同」不是靠列清單解決，是靠 **依序 try、第一個成功就停、全失敗退回保底頁**。
清單只是「加分項」，不是「必需項」—— 所以過期了也不會壞。

```kotlin
/**
 * 依序嘗試候選 Intent；第一個 startActivity 成功的就停。
 * 注意：不要用 resolveActivity() 判斷 —— Android 11 的套件可見性會讓它回 null，
 * 但 explicit component 仍可能啟動成功。一律 startActivity + catch。
 */
object SettingsDeepLink {
    fun open(context: Context, candidates: List<Intent>): Boolean {
        for (intent in candidates) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                context.startActivity(intent)
                return true
            } catch (_: ActivityNotFoundException) {
            } catch (_: SecurityException) {
            }
        }
        return false
    }

    private fun comp(pkg: String, cls: String) = Intent().setComponent(ComponentName(pkg, cls))

    /** 自啟動 / 後台執行管理 */
    fun autoStart(context: Context): Boolean {
        val brand = Build.MANUFACTURER.lowercase()
        val list = when {
            brand.contains("xiaomi") || brand.contains("redmi") || brand.contains("poco") -> listOf(
                comp("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
                comp("com.miui.securitycenter", "com.miui.powercenter.PowerSettingsInternalActivity"),
            )
            brand.contains("huawei") || brand.contains("honor") -> listOf(
                comp("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
                comp("com.hihonor.systemmanager", "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
            )
            brand.contains("oppo") || brand.contains("realme") || brand.contains("oneplus") -> listOf(
                comp("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"),
                comp("com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity"),
                comp("com.oneplus.security", "com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity"),
            )
            brand.contains("vivo") || brand.contains("iqoo") -> listOf(
                comp("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"),
                comp("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager"),
            )
            brand.contains("samsung") -> listOf(
                comp("com.samsung.android.lool", "com.samsung.android.sm.ui.battery.BatteryActivity"),
            )
            else -> emptyList()
        }
        // 保底：本 App 的詳情頁一定存在
        val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            .setData(Uri.fromParts("package", context.packageName, null))
        return open(context, list + fallback)
    }

    /** 開發人員選項（「行動數據一律保持啟用」在這裡面） */
    fun developerOptions(context: Context): Boolean = open(
        context,
        listOf(
            Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS),
            Intent(Settings.ACTION_SETTINGS),
        )
    )
}
```

> ⚠️ 若日後要對其他 App 宣告 `<queries>`，記得 manifest 要有對應 intent-filter，
> 否則 `queryIntentActivities` 一律回空。

### L3 — 教學：用「搜尋關鍵字」取代「品牌路徑」

品牌路徑清單是最脆弱的東西（HyperOS 一年改兩次選單）。跨品牌最穩的做法是
**打開設定 → 上方搜尋框 → 打關鍵字**。實測 HyperOS 2 的搜尋能直接命中下列項目。

| 要設定的東西 | 搜尋關鍵字（擇一） | 目標狀態 |
|---|---|---|
| 省電策略 | `電池` → 找本 App → `省電策略` | **無限制**（或 App 內按鈕代做） |
| 背景自啟動 | `自啟動` / `自動啟動` | 允許 |
| 5G 智慧省電 | `5G` / `省電` | **關閉** |
| 行動數據一律保持啟用 | `開發人員` → `行動數據` | **開啟** |
| 鎖螢幕後清理 | `記憶體` / `清理` | 從不（選用） |

---

## 4. 可直接貼出的通用教學（給 mobile01 版）

> **先分清楚是哪一種「斷」**
>
> - **螢幕關掉過一陣子就沒了** → 省電／Doze。看 A。
> - **連得上但沒有資料、或跑一陣子卡住** → 蜂巢被釋放或 NR 換手。看 B。
> - **速度慢但沒斷** → 那是路徑與重連成本，不是設定問題，調設定沒用。
>
> **A. 省電（最常見，也最好解）**
> 1. 開 App，它會自己跳出「加入電池白名單」，按下去、允許。
>    小米上這一步等於把「省電策略」設成「無限制」，不必自己點四層選單。
> 2. 若已按過但仍會斷，去 設定 → 搜尋「自啟動」→ 允許本 App。
> 3. 設定 → 搜尋「5G」→ 把「5G 智慧省電」**關掉**（它會在閒置時把 5G 降回 4G，
>    降級瞬間蜂巢介面與 IP 會變，代理必須重建，看起來就像斷線）。
>
> **B. 連著 Wi-Fi 時代理沒資料**
> 1. 設定 → 搜尋「開發人員選項」→ 找「行動數據連線一律保持啟用」→ **開啟**。
>    （手機連 Wi-Fi 時，蜂巢若被系統釋放，代理綁得到網路但封包出不去。）
> 2. 確認「私人 DNS」沒有指向一個在行動網路上解不開的主機
>    （設定 → 搜尋「私人 DNS」→ 先設「關閉」測一輪）。
> 3. **不要**把網路類型改成 4G —— 只是變慢，不會修好。
>
> **C. 兩個常見誤解**
> - 「網路共用硬體加速」與本 App 無關。那是給熱點 NAT 卸載用的，
>   而這個 App 是手機自己當 TCP 端點，流量根本不經過熱點轉發。
> - 「5G 優先」不等於「現在跑 5G」。NSA 架構下錨定在 4G、資料也常回報 4G，
>   5G 圖示只代表偵測得到 NR。看到 LTE 不是故障。

---

## 5. 實作狀態（2026-12-11 已落地）

1. ✅ **環境檢查頁**（`EnvCheck.kt` + `DebugActivity` 的「環境檢查」卡）：六項唯讀探測，
   每列帶等級與顏色，可修的項目帶「👉 去設定」。**不修改任何系統設定。**
2. ✅ **`Network` 遺失重建**：早在 `CellularNetworkManager` / `Socks5ProxyService`
   就做好了（`onLost` 只切換出口、不重建引擎；`onLinkPropertiesChanged` 清掉舊四元組）。
3. ⬜ **`mobile_data_always_on` 一鍵設定**：目前只偵測。要代寫得走 OmniADB-Host 的
   `grant_secure`（`WRITE_SECURE_SETTINGS`），寫入前先讀、已是 1 就不動作，寫完必須複驗。
4. ✅ **候選 Intent 鏈**（`SettingsDeepLink.kt`）：`when(brand)` 改成「清單 + 保底」，
   新增自啟動 / 開發人員選項 / 私人 DNS 三條鏈。

### 實測驗證（Xiaomi 2412DPC0AG / HyperOS 2 / Android 15）

| 驗證項 | 結果 |
|---|---|
| 六項偵測值與 `dumpsys` 一致 | ✅ `battery=unrestricted always_on=1 5g_save=0 egress=ccmni3/10.181.200.105/validated private_dns=off service=running` |
| WARN 路徑（把 `mobile_data_always_on` 設 0） | ✅ 顯示 ⚠️ 橘字 + 「👉 去設定」 |
| 深連結跳轉 | ✅ `SettingsDeepLink: opened android.settings.APPLICATION_DEVELOPMENT_SETTINGS (newTask=false)` |
| 返回後回到 App | ✅ 同一個 task（按返回不是回到桌面） |
| 返回後自動複驗 | ✅ `onResume` 重跑，數值即時更新為 PASS |

⚠️ **踩到的坑（已修）**：原本所有候選 Intent 都加 `FLAG_ACTIVITY_NEW_TASK`，
設定頁會開在另一個 task，**按返回直接掉到桌面** —— 「跳去改設定 → 回來自動複驗」永遠不會發生。
改成「只有非 Activity 的 context 才加 NEW_TASK」。

⚠️ **順手驗證到的一個真實案例**：把 `mobile_data_always_on` 設成 0 後，
蜂巢 PDN 在 Wi-Fi 為預設網路時真的被系統釋放（`egress=none`），
把值改回 1 才恢復（`egress=ccmni3/.../validated`）。這正是 issue #8 那個
「可 bind、可握手、資料不回」的成因，現在在 App 內看得見。

---

## 6. 待確認 / 未做

- **mobile01 原句**：目前只能從截圖推論「後面那個問題」是哪一類，需要原文才能定調。
- **RAT 顯示**：`getDataNetworkType()` 需要 `READ_PHONE_STATE`。為了顯示「現在 5G 還是 LTE」
  多要一個權限，CP 值不高 —— 建議改用「介面名 + IP + validated」表達，免權限。
- **`mobile_data_always_on` 的可寫性**：Android 12+ 由 `TelephonyNetworkFactory` 決定實際行為，
  部分機型／電信商會忽略。寫入後必須複驗，不能假設成功。
- **`power_center_5g_save_mode` 只在 HyperOS 確認存在**，其他品牌 key 不同，不可硬寫。
