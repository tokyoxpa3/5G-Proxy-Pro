# 5G Proxy Pro (AndroidProxy)

[English](README.md) · **繁體中文** · [한국어](README.ko.md)

[<img src="assets/f-droid-badge.png" alt="Get it on F-Droid" height="80">](https://f-droid.org/packages/com.tokyoxpa3.androidproxy/)
[<img src="assets/github-badge.png" alt="Get it on GitHub" height="80">](https://github.com/tokyoxpa3/5G-Proxy-Pro/releases/latest)

一個將手機 **5G / 蜂巢式網路流量強制鎖定並透過 SOCKS5 伺服器分享**的 Android App，免 root。

**這個 App 解決兩件事**

**1. 熱點被限速，或被判定成「熱點分享」。** 熱點能用，但跑掉幾百 MB 之後速度就崩；方案裡有一份很小、很快就用完的「熱點／分享」額度；透過熱點連的裝置比手機本身慢，甚至直接被擋。

**2. 家裡的 Wi-Fi 比 5G 還慢。** 租屋族只能用房東給的那條線，偏遠地區的有線寬頻往往只到 100 Mbps，但手機的 5G 快得多。

- **家裡的其他裝置**：把它們的 SOCKS5 指向手機，裝置留在原本的 Wi-Fi，對外流量走 5G。
- **手機自己**：同一支手機同時跑兩個 App——**Pro** 提供走 5G 的代理，**Client** 把這支手機自己的流量導進去，並把 Pro 排除在隧道外。私網網段（10/8、172.16/12、192.168/16、link-local、IPv6 ULA）**刻意不進隧道**，所以 SMB／NAS／印表機／投放仍然直連 Wi-Fi 跑區網速度，只有對外流量走 5G。這個分流才是重點：沒有它，`192.168.x.x` 會被送進行動網路，而那裡沒有你的 NAS。

**為什麼一般的熱點會被抓到。** 熱點這件事寫在封包裡，不在設定裡。手機當路由器的時候，每個被轉發的封包離開時 TTL 都會減一（Windows 客戶端 128 → 127，Linux／macOS 64 → 63），而且帶著客戶端自己的 TCP 指紋——桌機的協定堆疊，不是 Android 的。這是電信商能讀到最便宜的兩個訊號。VPN 救不了：VPN 改的是流量從哪裡出去，不是它看起來像不像被轉發。

**這個 App 換的是做法。** 手機不再當路由器，而是自己當終點。每一條連線都由手機自己重新發起，所以離開 modem 的是「一個普通 Android App 發出的普通封包」——TTL 64、Android 指紋、沒有轉發跳點。筆電只要把 SOCKS5 指向手機，它產生的流量從頭到尾不經過 tether 這條路。

三個限制，先講清楚，因為它們真的會影響你：

- 它是**代理，不是 VPN**。你要把程式指向它——瀏覽器、`curl`、套件管理器，或 per-process 的轉導工具。它不會透明地接管整台裝置。
- 它拿掉的是**結構性**破口（TTL、指紋、轉發跳點）。這不等於無法偵測：電信商也會看流量型態與協定行為，那些沒變。
- 它藏不住**用量**。方案沒流量了，任何代理都救不了。

底層：使用 Android 的 `ConnectivityManager.requestNetwork()` 鎖定蜂巢式網路（TRANSPORT_CELLULAR），配合原生 C 實作的 SOCKS5 伺服器（epoll 多路複用），將經由 **5G 網路的 TCP/UDP 流量**透過代理分享給其他裝置（同 Wi-Fi 下的手機、電腦等）。

> This app locks your device to the cellular (5G/4G) connection and exposes a SOCKS5 proxy over Wi-Fi, so other devices can route their traffic through the phone's cellular network. The proxy engine is a native C (epoll-based) implementation stripped via JNI.

---

## 功能特色

- 🔒 **強制鎖定蜂巢式網路** — 透過 `NetworkRequest` 將 Socket 綁定到 5G 網路（`Network.bindSocket`），不受 Wi-Fi 干擾
- 🔑 **可選帳密認證**（RFC 1929）— 預設無認證（開放代理）；**帳號與密碼兩者都填寫**才會啟用認證，任一欄位留空即不啟用（避免空值放行任意輸入）
- 🧦 **完整 SOCKS5 代理** — 原生 C 引擎（epoll，可併發），支援 TCP（CONNECT）與 UDP（ASSOCIATE），IPv4 / IPv6 / 網域 (DOMAIN) 地址皆支援
- 🛰️ **只綁定 LAN 介面** — 監聽器僅綁定 Wi-Fi / 熱點分享 / USB 分享等區域網路位址（另有本機 loopback 供健康檢查），**絕不暴露在行動網路介面上**
- 🧵 **UDP-in-TCP** — 自訂擴充指令 `0x04`：UDP relay 資料以 frame 走同一條 TCP 連線，不受 UDP 壅塞/優先權影響（見下方協定規格）
- 🔁 **IPv6 優先 Happy Eyeballs** — TCP 連線以 RFC 8305 錯開競速：IPv6 先行、IPv4 延後 250ms 接手，先成功者勝出（先前為 IPv4 偏好的並行競速）
- ❤️ **20 秒循環心跳** — 防止 5G 掉線或進入省電模式
- 🛡️ **原生引擎健康檢查** — 每 10 秒驗證 SOCKS5 伺服器存活，異常自動重啟；內建停止旗標，不會與「使用者按下停止」競態造成殭屍監聽
- 📢 **真實狀態回報** — Service 透過 callback 回報實際狀態（啟動中/運行中/暫停/重建中/已停止/失敗），UI 不靠猜測
- 🔔 **通知權限** — Android 13+ 啟動前會請求 `POST_NOTIFICATIONS`，前景服務通知正常顯示
- 🔌 **可選開機自動啟動** — **預設關閉**。開啟後只有在「關機前代理仍在執行」時才會還原；按過停止就會清掉旗標，停止不會被悄悄推翻。開機初期網路尚未就緒時每 15 秒重試一次（最多 5 次），不會直接放棄
- 🧪 **內建 SOCKS5 自我檢測 + 一鍵診斷報告** — 走完整代理路徑（TCP 連線 → SOCKS5 握手 → 認證 → CONNECT → 資料回流），逐步標示 pass/fail，精確定位故障步驟，並可一鍵複製診斷報告
- 📶 顯示 Wi-Fi 內網 IP / 熱點分享 IP / 5G 公網 IP，附「刷新狀態」按鈕、上次退出原因（低記憶體、崩潰等）

---

## 系統需求（編譯環境）

| 項目 | 版本 |
|---|---|
| JDK | 17+ |
| Android SDK Platform | 34 (compileSdk) |
| Android NDK | **26.3.11579264** |
| CMake | **3.22.1** |
| Gradle (wrapper) | 8.4（自動下載） |
| Android Gradle Plugin | 8.1.2 |
| Kotlin | 1.9.20 |
| 最低 Android 版本 | Android 8.0 (API 26)，需支援蜂巢狀網路與 `requestNetwork()` |

> ⚠️ NDK 與 CMake 必須精確安裝 **26.3.11579264** 與 **3.22.1**，否則建置會失敗。

---

## 編譯教學

### 方法一：Android Studio（推薦）

1. 安裝 [Android Studio](https://developer.android.com/studio)（內含 JDK 17）
2. **SDK Manager**（Settings → Languages & Frameworks → Android SDK → SDK Tools）安裝：
   - **NDK (Side by side) → 26.3.11579264**
   - **CMake → 3.22.1**
3. 用 Android Studio 開啟 `AndroidProxy` 資料夾，等待 Gradle 同步完成
4. 選單 **Build → Build App Bundle(s) / APK(s) → Build APK(s)**
5. APK 位置：`app\build\outputs\apk\debug\app-debug.apk`

### 方法二：命令列（無需 Android Studio）

```powershell
# 前置需求：JDK 17+、Android SDK、NDK 26.3.11579264、CMake 3.22.1
# 首次需建立 local.properties（指向你的 SDK 路徑）：
#   sdk.dir=C:\\Users\\你的使用者\\AppData\\Local\\Android\\Sdk

cd AndroidProxy

# Debug 版（含自動簽名）
.\gradlew.bat assembleDebug

# Release 版（註：目前使用 Debug 簽署，見下方說明）
.\gradlew.bat assembleRelease

# 安裝到已連接的手機
.\gradlew.bat installDebug
```

- **Windows**：`gradlew.bat`　**macOS / Linux**：`./gradlew`
- 產出位置：
  - Debug：`app/build/outputs/apk/debug/app-debug.apk`
  - Release：`app/build/outputs/apk/release/app-release.apk`

---

## 安裝到手機

1. 手機開啟「開發者選項」→ 開啟「USB 偵錯」
2. 連接 USB，執行 `adb devices` 確認出現 `device`
3. 安裝：

```powershell
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

4. 安裝完畢後，需要 **使用系統連接受權**（`FOREGROUND_SERVICE_CONNECTED_DEVICE`），App 首次執行會提示允許電池最佳化白名單，建議照提示操作（尤其小米/三星使用者）。

---

## 使用方式

### 拓撲總覽

一台 **5G 行動網路的手機**當「伺服器」就夠了，不需要第二台手機。這台手機安裝 5G-Proxy-Pro，本身就是一個 **SOCKS5 伺服器**，最後的出口一律走這台手機自己的 5G 卡。

**客戶端不限電腦**：任何支援 SOCKS5 的裝置都行——手機/平板用 5G-Proxy-Client 導過去，電腦用 NetRedirector 指定要轉的程式。

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="assets/topology-dark.svg">
  <img src="assets/topology-light.svg" alt="拓撲：手機把 Wi-Fi 留作區網連線，對外流量走 5G 出去。SMB／NAS 流量永遠不會進入隧道。" width="1200">
</picture>

手機（伺服器）與客戶端的連法，以下三種都行：

1. **連同一個 WiFi**：手機與客戶端都連上同一台路由器，在同一區網內。
2. **手機開 WiFi 熱點**：手機自己當 AP，讓其他裝置連它，但不直接上網，而是通過 SOCKS5 上網。
3. **USB Tethering（USB 網路共用）**：手機用 USB 線接電腦，走 USB 網路共用。缺點是只能連一台裝置；若客戶端裝置要作為伺服器、讓其他裝置繼續往下跳也可以，只是配置較麻煩。

> 💡 不管手機用哪種方式跟客戶端連，**經由 SOCKS5 代理出去的流量全都走手機自己的 5G 行動網路**——這是 5G-Proxy-Pro 強制的。若手機本身連著 WiFi 上網，本機雖優先使用 WiFi 線路，但代理出去的流量一律走 5G。

### 三件套：誰裝在哪、走哪條路

| App | 平台 | 角色 | 說明 |
|---|---|---|---|
| **5G Proxy Pro**（本專案） | Android | 伺服器 | 裝在**有那張 SIM 卡**的手機；鎖定蜂巢網路，開 SOCKS5 出口 |
| [5G Proxy Client](https://github.com/tokyoxpa3/5G-Proxy-Client) | Android | 客戶端 | 用 TUN 把整台手機／平板導進 Pro；可 per-App 分流、私網不進隧道 |
| [NetRedirector](https://github.com/tokyoxpa3/NetRedirector) | Windows | 客戶端 | 驅動層（WinDivert）per-process 規則，遊戲／更新器／UDP 也能走代理 |

三種常見情境（一支手機就夠）：

**A. 筆電／桌機走 5G**（Pro + NetRedirector）

1. 有 SIM 的手機裝 Pro → 啟動 → 記下「Wi-Fi 代理」`IP:1080`
2. 電腦與手機同一個 Wi-Fi（或手機開熱點、或 USB 分享）→ 以管理員身分開 NetRedirector
3. Proxies 分頁新增 SOCKS5 → 填 `IP:1080` → Monitor 分頁按開始 → 對吃流量的進程右鍵建規則 → **協議選 ALL**（TCP + UDP）
4. 驗證：`curl -x socks5h://手機IP:1080 https://ipv4.icanhazip.com` 應等於 Pro 顯示的「行動網路 IP」

**B. 另一支手機／平板整台走 5G**（Pro + Client）

1. 裝 Client → 伺服器填 Pro 的 `IP`、埠 `1080`（Client 連的是手機熱點時，按「📡 代入閘道 IP」一鍵填入）→ 建議勾「UDP relay 走 TCP」與「Remote DNS」
2. 想讓某些 App 走本機 → 隧道模式選「排除勾選的 App」
3. 啟動隧道 → 驗證同上

**C. 同一支手機：區網走 Wi-Fi、外網走 5G**（Pro + Client 同機）

1. 同一支手機同時裝 Pro 與 Client，Pro 啟動
2. Client 伺服器填本機 Wi-Fi IP（例 `192.168.1.178`）；隧道模式選「排除勾選的 App」並勾「同機共存（5G Proxy Pro）」——Client 會把 Pro 留在隧道外，兩者才不會互相搶 VpnService
3. Client 只把公網單播導進隧道，私網網段（10/8、172.16/12、192.168/16、link-local、IPv6 ULA）留在原本的連線上 → NAS／SMB／印表機走區網，對外走 5G

**Client 連的是手機熱點時**：Pro 就跑在熱點的閘道上（例 `192.168.43.1`），而 Android 熱點每次重開都會換網段。Client 的「📡 代入閘道 IP」按鈕可一鍵填入目前 Wi-Fi 閘道；勾選「自動代入 Wi-Fi 閘道 IP（手機熱點）」後，開 App、網路變化、啟動隧道前，以及開機自啟／快速設定磁貼啟動時都會自動代入，不用每次手動改。（同機 Wi-Fi 情境 C 不要勾這個，因為閘道是路由器，不是 Pro。）

### 操作步驟

1. 開啟 App（5G Proxy Pro）
2. 輸入代理連接埠（預設 `1080`）
3. （可選）輸入「使用者」與「密碼」——**兩者都留空 = 無認證（開放代理）**；**兩者都填寫**才會啟用認證（RFC 1929），任一欄位留空即為無認證。**代理運行中修改帳密會即時套用**（新連線生效，已連線的舊連線不受影響），不需停止重啟
4. Android 13+ 首次啟動會請求**通知權限**，允許後前景服務通知才能正常顯示（拒絕仍可運行，App 會提示）
5. 點「🚀 Start 5G Proxy」，等待狀態顯示「✅ 5G Proxy Running」
6. 在同一個 Wi-Fi 下的其他裝置設定 SOCKS5 代理（例如手機 Wi-Fi 進階設定，或電腦系統 Proxy 設定）：

```
伺服器：手機的 Wi-Fi IP（App 會顯示）
連接埠：1080
通訊協定：SOCKS5
使用者名稱：<有設定才需要填>
密碼：<有設定才需要填>
```

> ⚠️ 若未設定帳密即為開放代理，任何能連到手機位址的人都能使用。請務必只在信任的區域網路使用，或設定帳密保護！
>
> ℹ️ 代理監聽器**只綁定 LAN 介面**（Wi-Fi / 熱點 / USB 分享，另有本機 loopback 供健康檢查），無法從行動網路介面存取；若裝置沒有任何可用 LAN 介面，啟動會失敗並顯示錯誤訊息。

停止方式：回到 App 點「🛑 Stop Proxy Service」。停止後所有監聽器會立即關閉、Port 完全釋放，且不會被系統或健康檢查悄悄重啟（v1.4.0 起）。

---

## 專案架構

```
AndroidProxy/
├── app/src/main/
│   ├── java/com/tokyoxpa3/androidproxy/
│   │   ├── DebugActivity.kt           # 主介面 + 自我檢測 + 熱點 IP 顯示
│   │   ├── Socks5ProxyService.kt     # 前台服務：鎖定 5G、啟動 C 引擎
│   │   ├── NativeEngine.kt           # JNI 橋接（socketProvider 回呼）
│   │   ├── SelfTest.kt               # 內建自我檢測（走完整代理路徑）
│   │   ├── Socks5ClientProtocol.kt   # 自我檢測用的 SOCKS5 客戶端協定（純函式）
│   │   ├── DnsCache.kt               # DNS 快取 + single-flight（純協調邏輯）
│   │   ├── HappyEyeballs.kt          # RFC 8305 連線競速（純決策邏輯）
│   │   ├── IpLiteral.kt              # IP 字面值判斷（不觸發 DNS）
│   │   ├── PowerPermissionHelper.kt  # 各品牌電池最佳化白名單引導
│   │   └── network/
│   │       ├── CellularNetworkManager.kt  # requestNetwork() 鎖定與釋放
│   │       ├── PublicIPChecker.kt         # 5G 公網 IP 查詢
│   │       └── HotspotManager.kt          # 熱點分享 IP 偵測
│   └── cpp/
│       ├── jni_bridge.c         # JNI 註冊、Java↔C 呼叫橋樑
│       ├── simple-socks5.c      # epoll SOCKS5 引擎（TCP/UDP）
│       ├── socks5_protocol.h    # 純協定解析/封裝宣告（TCP 握手 + UDP datagram，host 可測）
│       ├── socks5_protocol.c    # 純協定解析/封裝實作（零 socket 依賴）
│       └── CMakeLists.txt
```

### 流量路徑

```
[客戶端] --SOCKS5--> [App: C 引擎簡單] --JNI--> [Java: Network.bindSocket(5G)] --> [電信網路]
```

C 引擎收到客戶端連線後，透過 JNI 呼叫 Java `createSocketBoundToNetwork()`，使用電子網路專屬的 Socket 進行真正的資料傳輸，確保所有流量走 5G/蜂巢狀，而非 Wi-Fi。

---

## UDP-in-TCP 協定規格（自訂擴充指令 0x04）

標準 SOCKS5 的 UDP relay 走獨立的 UDP 通道（UDP ASSOCIATE）；本伺服器另支援自訂指令 `0x04`「UDP ASSOCIATE over TCP」，UDP 資料以 frame 形式走**同一條 TCP 控制連線**，避免 UDP 在壅塞網路上被丟棄、以及 NAT/防火牆對 UDP 的影響。

### 握手

```
Client → Server: {0x05, 0x04, 0x00, 0x01, 0,0,0,0, 0,0}   （SOCKS5 request，cmd=0x04）
Server → Client: {0x05, 0x00, 0x00, 0x01, BND.ADDR, BND.PORT}（標準成功回覆，BND 全 0）
```

成功回覆後，同一條 TCP 連線雙向以 frame 承載 UDP datagram。

若伺服器回覆 `REP≠0`（不支援 0x04，或**暫時拒絕**——例如連線額度／UDP slot 耗盡、5G UDP socket 建不起來），伺服器會依 RFC 1928 送完失敗回覆後**直接關閉該條 TCP 連線**。因此客戶端**必須另開一條新連線**再退回標準 `0x03`（UDP ASSOCIATE）；續用原連線只會拿到 EOF，而且那個失敗會被誤判成網路斷線，觸發客戶端不必要的自動重連。

失敗回覆的 REP 語意：

| REP | 意義 | 伺服器端情境 |
|---|---|---|
| `0x01` | general SOCKS server failure | 連線數達 `MAX_CONCURRENT_CONNS`，或 UDP slot 用盡（**伺服器資源耗盡**，非目標問題） |
| `0x04` | host unreachable | 目標不可達，含 5G 出口 UDP socket 建置失敗 |

客戶端宜把兩者都歸類為**伺服器端拒絕／忙碌**（協定層），而非網路層斷線。

### Frame 格式（雙向相同）

```
+--------+--------+-----...------+
| len_hi | len_lo | SOCKS5 UDP datagram |
+--------+--------+---------------------+
```

- `len`：16-bit **network order**，為後方 datagram 的總位元組數（不含長度欄本身）
- datagram 採用標準 SOCKS5 UDP header：

```
+----+------+------+----------+----------+----------+
|RSV | FRAG | ATYP | DST.ADDR | DST.PORT |   DATA   |
+----+------+------+----------+----------+----------+
| 2  |  1   |  1   | Variable |    2     | Variable |
```

- `RSV=0`、`FRAG=0`
- `ATYP=0x01`（IPv4，表頭 10B）、`ATYP=0x04`（IPv6，表頭 22B）或 `ATYP=0x03`（網域，表頭 `4 + 1 + len + 2`，可變長）
  - `ATYP=0x03` 是 RFC 1928 §7 明文允許的 —— UDP request header 的 `ATYP` 與 §5 的 TCP CONNECT 共用同一組定義（0x01/0x03/0x04）。5G-Proxy-Client 開啟 **Remote DNS** 時，客戶端手上只有 fake IP、真名必須由伺服器以**自身出口**解析，送出的就是網域 frame；只認 0x01/0x04 會讓這類 frame 被靜默丟棄（QUIC 等 UDP 全滅）
  - 伺服器端以**蜂巢式網路**解析（`Socks5ProxyService.resolveWithCache`：IP 字面值快路徑 + 共用快取 + `DnsResolver` 逾時 + 併發背壓），**不走系統 `getaddrinfo`** —— 那會用預設網路，在 Pro 手機上可能繞回 VPN。解析結果有 60 秒 TTL 快取（`simple-socks5.c` 的 `resolve_domain_sockaddr`）；解析失敗則丟棄該 frame 並記錄 log
- 伺服器收到 frame 後解析目標位址，以 5G socket `sendto`；收到 5G 回覆後以來源位址封裝為 frame 送回客戶端（v4-mapped 一律輸出 ATYP=0x01）

### 實作位置

- `app/src/main/cpp/simple-socks5.c` → `handle_udp_tcp_session()`（`handle_handshake` 分派 cmd==0x04）

### 搭配客戶端

- 5G-Proxy-Client 勾選「UDP relay 走 TCP（UDP-in-TCP）」即使用本協定；對一般 SOCKS5 伺服器會自動退回標準協定，兩者皆可互通。
- 客戶端開啟 **Remote DNS** 時，UDP frame 會帶 `ATYP=0x03`（網域），需要伺服器端配合解析 —— 見上方 Frame 格式第 3 點。
- 退回標準 `0x03` 時客戶端會**重新建立一條連線**（本伺服器在回覆 `REP≠0` 後會關閉原連線），並把該次失敗歸類為協定層、**不觸發**自動重連看門狗。因此「勾了 UDP-in-TCP 就無法連線」在客戶端舊版是個會引發重啟迴圈的 bug；伺服器端的職責只有「誠實回覆 `REP≠0` 並關閉」。

---

## 注意事項

- **Release 版預設不簽名**：若要自行發布 APK，請在專案根目錄建立 `keystore.properties`（格式見下方），並準備一個正式 keystore；若沒有該檔案，Release 版會輸出未簽名的 APK，供 F-Droid 等第三方以自身金鑰簽署。
- App 僅於「鎖定蜂巢狀網路」的狀態下運作，若沒有蜂巢狀訊號（無 SIM 卡）服務將無法啟動。
- **可與本機 VPN 同時運作，前提是本 App 被排除在 VPN 之外**：啟動時會實際嘗試把 Socket 綁定到蜂巢式出口（`Network.bindSocket`），**bind 成功才啟動**，失敗才拒絕並提示原因。「系統裡有 VPN」本身不再是拒絕啟動的理由 —— per-app VPN（split tunneling）未包含本 App 時，蜂巢式出口完全可用。
  - 若本 App 被納入 VPN 隧道，`bindSocket` 會被系統以 `EPERM` 拒絕。此時請在 VPN 的「分應用 / 排除清單」中**排除本 App**（套件名 `com.tokyoxpa3.androidproxy`），而**不是**關閉 VPN —— 關掉 VPN 就等於放棄整個用途。
  - 同機並存的實例：本 App 連著 Wi-Fi 提供 5G 代理時，同一支手機再跑 5G-Proxy-Client（伺服器位址填本 App 顯示的「Wi-Fi 代理」IP）並把本 App 排除在隧道外，即可讓手機自身的流量也走 5G。客戶端**只把公網單播**導進隧道，私網網段留在本機連線上——SMB／NAS 照樣以區網速度運作，只有對外流量走 5G。詳見 5G-Proxy-Client 的 `TUTORIAL.md`。
  - 被 VPN 阻擋時（bind 被拒且蜂巢式仍經系統驗證可用）健康檢查會標示 `BLOCKED_BY_VPN` 並**刻意不自動重建** —— 重啟解決不了設定問題，只會陷入重啟迴圈；真正的斷線則仍走原本的「連續 3 次失敗自動重建」。
- 專案包含 `local.properties`（SDK 路徑）與 `.gradle/`、`build/`、`.cxx/` 等產生目錄，這些已被 `.gitignore` 忽略，不會上傳。

## 網路使用說明

代理服務本身**只做本機監聽與轉送**，不會自行對外連線；以下情況會產生對外連線：

| 功能 | 目的地 | 時機 |
|---|---|---|
| 原生引擎健康檢查 | `connectivitycheck.gstatic.com` / `captive.apple.com` / `connect.rom.miui.com`（依序備援，透過 5G） | 每 10 秒，驗證伺服器存活 |
| 公網 IP 顯示 | `api.ipify.org` | 按下「刷新狀態」時 |
| 自我檢測 | example.com（透過 5G 代理） | 僅在點擊「自我檢測」時 |

所有代理流量（客戶端透過 SOCKS5 轉送）都經由鎖定的蜂巢式網路介面輸出。

### Release 簽名設定（自行發布時）

在專案根目錄建立 `keystore.properties`（已被 `.gitignore` 忽略，不會上傳）：

```properties
storeFile=C:/path/to/your-release.keystore
storePassword=你的儲存庫密碼
keyAlias=你的金鑰別名
keyPassword=你的金鑰密碼
```

之後執行 `.\gradlew.bat assembleRelease` 即會以正式金鑰簽名。

---

## 授權

本專案以 **MIT License** 授權釋出，詳見 [LICENSE](LICENSE)。
