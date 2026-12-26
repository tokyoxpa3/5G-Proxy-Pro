# APK.TW 分享文（三位一體：5G Proxy Pro + 5G Proxy Client + NetRedirector）

> 用途：直接貼到 APK.TW。本文「貼文本文」區塊是**純文字排版**（沒有 Markdown 星號與表格管線），
> 全選複製貼進 Discuz 編輯器不會走位；表格已改成清單。要加粗請在論壇編輯器選取後按 B。
> 定位：只介紹自家三件套，不做他牌比較、不談 VoWiFi。

---

## 發文前檢查（不貼進論壇）

1. **標題**：已定為下面 ①（使用者指定，補了「卻」與空格讓語句通順）。
2. **分類**：Android 軟體 / 應用程式（或站方對應的「原創 / 分享」分類）。
3. **配圖**：實機截圖已放在 `docs/images/apk-tw/`（小米 2412DPC0AG / Android 15 / HyperOS，Pro 1.9.3、Client 1.7.0）。插入位置見下方「配圖位置」。
   - `01-pro-main.png`：Pro 主畫面（Running + Wi-Fi 代理 IP + 流量）
   - `02-pro-envcheck.png`：Pro 環境檢查（電池優化～背景執行全綠）
   - `03-pro-selftest.png`：Pro 自我檢測通過（TCP／SOCKS5 握手／CONNECT／資料回流）
   - `04-client-main.png`：Client 主畫面（📡 代入閘道 IP 按鈕、自動代入 Wi-Fi 閘道 IP 勾選、同機共存）
   - `05-netredirector-monitor.png`：NetRedirector Monitor 分頁（進程 → Proxy/Direct/Blocked）
   - ⚠️ 截圖前確認沒拍到 **Control API 權杖**、家裡其他裝置的 MAC / IP；Pro 的診斷報告貼之前也先掃一眼。
4. 內文只講自家架構與邊界，不點名、不貶低其他專案。
5. 先準備好下面「留言區回覆模板」，前幾樓有人問直接貼。

### 配圖位置（論壇貼圖用）

| 圖 | 檔案 | 插在 |
|---|---|---|
| 圖 1 | `01-pro-main.png` | 開場四條痛點之後、「先講結論」之前 |
| 圖 2 | `04-client-main.png` | 「三、② 5G Proxy Client」那段之後 |
| 圖 3 | `05-netredirector-monitor.png` | 「三、③ NetRedirector」那段之後 |
| 圖 4 | `02-pro-envcheck.png` | 「四、先講清楚它做不到什麼」第 5 點（廠商省電）之後 |
| 圖 5 | `03-pro-selftest.png` | 「五、情境 A」驗證步驟之後 |

---

## 標題備選

① 將 5G 行動網路透過 Wi-Fi 熱點分享卻被限速？把 5G 手機變成 SOCKS5 出口：免 Root 三件式方案
② 【原創分享】不 Root、不刷機：用「代理」取代「熱點」，讓筆電、平板、另一支手機全走 5G
③ 【架構筆記】TTL 127 與 TTL 64 的差別：為什麼熱點會被電信商認出來，而 SOCKS5 代理不會

---

## 貼文本文（從下一行開始全選複製）

將 5G 行動網路透過 Wi-Fi 熱點分享卻被限速？把 5G 手機變成 SOCKS5 出口：免 Root 三件式方案

如果你遇過下面任何一條，這篇是寫給你的：

▪ 手機吃到飽，開熱點給筆電，跑幾百 MB 後速度直接崩
▪ 方案裡有一小包「熱點分享」額度，用完就沒了
▪ 租屋處 Wi-Fi 只有 100M，手機 5G 隨便測都 300M 以上
▪ 出國用當地 SIM，熱點被限、或根本不能分享

先講結論：問題不在「熱點」這個功能，而在「熱點」在封包上留下的指紋。

這篇分享我自己寫的三個開源工具：手機端的 5G Proxy Pro（伺服器）、Android 端的 5G Proxy Client、Windows 端的 NetRedirector。三個搭起來，就是「讓所有裝置走那支手機的 5G，但不經過熱點轉發」。


▍一、熱點為什麼會被認出來（不是陰謀論，是封包結構）

手機開熱點，等於手機當路由器，幫其他裝置轉發封包。這件事寫在封包裡：

▪ TTL 少一：Windows 送出的封包 TTL 是 128，經過手機轉發變 127；Linux / macOS 是 64→63。手機自己發的封包是 64，不會少。
▪ TCP 指紋不同：轉發出去的是筆電的協定堆疊，不是 Android 的。
▪ 轉發跳點：封包確實多經過了一台裝置。

這三個訊號是電信商最容易讀到的。VPN 解決不了——VPN 改的是「流量從哪裡出去」，不是「它看起來像不像被轉發」。


▍二、換個做法：手機不當路由器，當終點

5G Proxy Pro 的做法是：手機不轉發別人的封包，而是自己當 SOCKS5 伺服器。每一條連線都由手機上的 App 重新發起，所以離開手機的是「一支普通 Android App 發的普通封包」：

▪ TTL 64
▪ Android 的 TCP 指紋
▪ 沒有轉發跳點
▪ 用 ConnectivityManager.requestNetwork() 鎖定蜂巢網路，Network.bindSocket() 綁定出口——Wi-Fi 只拿來當區網

筆電、平板只要把 SOCKS5 指向手機，流量從頭到尾不經過 tether。不是「藏得比較好」，是根本沒走那條路。


▍三、三件套各自負責什麼

① 5G Proxy Pro（Android，伺服器端）—— 裝在「有那張 SIM 卡」的那支手機

▪ 免 root、免 ADB；原生 C（epoll）SOCKS5 引擎，支援 1000 並發連線
▪ TCP CONNECT + UDP ASSOCIATE，另支援自訂 0x04「UDP-in-TCP」：UDP 資料走同一條 TCP，QUIC / 遊戲比較不會被 UDP 壅塞拖垮
▪ IPv4 / IPv6 / 網域，Happy Eyeballs（RFC 8305）
▪ 只綁 LAN 介面（Wi-Fi / 熱點 / USB + 本機 loopback），不會暴露在行動網路
▪ 帳密認證（RFC 1929），兩欄都填才啟用；留空就是開放代理，只在信任的區網用
▪ 環境檢查 + 一鍵診斷報告：抓得到「被系統凍結幾次、幾秒」「熱點介面消失幾秒」「停滯統計」——這幾項是用來分辨三種長得一樣的斷線：行動網路被收回、熱點被省電關掉、App 被廠商凍結
▪ 開機自動啟動（預設關閉；只還原「關機前還在跑」的狀態，按過停止不會被偷偷拉起來）

② 5G Proxy Client（Android，客戶端）—— 給手機 / 平板整台走 5G

▪ VpnService TUN 把整台裝置導向 SOCKS5；使用者空間 TCP 狀態機、UDP / QUIC
▪ UDP-in-TCP、Remote DNS（fake IP，網域交給伺服器解析）
▪ Per-App 三模式：全局 / 白名單 / 排除
▪ 私網網段（10/8、172.16/12、192.168/16、link-local、IPv6 ULA）不進隧道 → 同機使用時 SMB / NAS / 印表機 / 投放照樣走區網
▪ 斷線軟重連（不拆 TUN，避免洩漏真實 IP）、開機自啟、快速設定磁貼、多組設定檔匯入匯出
▪ 最新版多了「📡 代入閘道 IP」：手機開熱點給其他裝置連時，Pro 就跑在熱點的閘道上（例 192.168.43.1），而 Android 熱點每次重開都會換網段。按一下代入目前 Wi-Fi 閘道；勾「自動代入 Wi-Fi 閘道 IP（手機熱點）」後，開 App、網路變化、啟動隧道前、開機自啟與快速設定磁貼啟動都會自動填好，不用每次手動改

③ NetRedirector（Windows，客戶端）—— 給電腦

▪ 系統代理只服務「願意讀它的程式」，而且只管 TCP；遊戲啟動器、更新器、P2P 全繞過
▪ NetRedirector 走驅動層（WinDivert）做 per-process 規則，程式繞不過去
▪ 協議記得選 ALL（TCP + UDP）；在 Monitor 分頁看哪個進程在吃流量，右鍵直接建規則，不用猜檔名
▪ 另外也有 SOCKS5 / HTTP 代理、多埠 Hub、網卡故障轉移、IPv6、區網自動直連


▍四、先講清楚它做不到什麼（這區比功能重要）

1. Pro 是代理，不是 VPN。它不會透明接管整台手機；要嘛用 Client，要嘛用 NetRedirector。
2. 拿掉的是結構性破口（TTL、指紋、轉發跳點），不等於無法偵測。電信商還是會看流量型態與用量。
3. 藏不住用量。方案沒流量了，或門號已被降速（電信商限的是整個門號，不是單條連線），任何代理都救不了。
   30 秒判別：暫停更新，只開網頁測速。正常 → 是那個程式沒走代理；一樣慢 → 門號被降速，等結算週期或換方案。
4. 一支手機只有一個 VpnService 槽位。已經裝了其他 VPN App 的手機，Client 起不來；Pro 可以，但要把 Pro 排除在 VPN 外（分應用 / 排除清單加 com.tokyoxpa3.androidproxy）。
5. 廠商省電是真正的魔王。小米 / vivo / OPPO 請把「自啟動」與「背景高耗電」給過，設定頁搜關鍵字比記路徑可靠；Pro 的環境檢查會直接告訴你是 App 被凍結，還是熱點被系統關掉。
6. 沒設帳密就是開放代理，只在信任的區網用，或把帳密兩欄都填上。


▍五、怎麼開始（不用兩支手機，一支就夠）

情境 A：筆電 / 桌機走 5G
1. 有 SIM 的那支手機裝 Pro → 埠 1080（可設帳密）→ 一鍵開啟 → 記下顯示的 Wi-Fi 代理 IP:Port
2. 電腦與手機同一個 Wi-Fi（或手機開熱點、或 USB 分享）→ 裝 NetRedirector（以管理員身分執行）
3. Proxies 分頁新增 SOCKS5 → 填 IP:Port → Monitor 分頁按開始 → 對吃流量的進程右鍵建規則 → 協議選 ALL
4. 驗證：curl -x socks5h://手機IP:1080 https://ipv4.icanhazip.com → 要等於 Pro 顯示的「5G 行動 IP」

情境 B：另一支手機 / 平板整台走 5G
1. 裝 Client → 填 Pro 的 IP:Port（Client 連的是手機熱點時，按「📡 代入閘道 IP」一鍵填入，不用自己找網段）→ 建議勾 UDP-in-TCP + Remote DNS
2. 想讓某些 App 走本機（例如區網投放）→ Per-App 選「排除」
3. 啟動隧道 → 驗證同上（手機瀏覽器開 ipify）

情境 C：只有一支手機，家裡 Wi-Fi 比 5G 慢
1. 同一支手機同時裝 Pro + Client
2. Client 的伺服器位址填本機 Wi-Fi IP，Per-App 用「排除」把 Pro 勾起來（或白名單模式只勾要走的 App）
3. Client 只把公網單播導進隧道，私網網段留在原連線 → NAS / SMB / 印表機走區網，對外走 5G


▍六、附：回報格式（有問題照這個貼，我比較好幫你抓）

▪ 機型 / 系統版本 / ROM（例：Xiaomi 2412DPC0AG / Android 15 / HyperOS 2.0）
▪ 電信商 / 方案 / 是否吃到飽 / 是否漫遊
▪ 情境（A 筆電 / B 手機 / C 同機）
▪ 症狀（完全連不上 / 連上但很慢 / 用一陣子斷 / 只有某個 App 不走）
▪ Pro 環境檢查那頁的「背景執行」「客戶端連線介面」兩行，以及診斷報告的 Freeze / LanBind
▪ 測試：curl 的結果 vs Pro 顯示的 5G IP


▍七、載點與授權

▪ 5G Proxy Pro（伺服器）：GitHub Releases / F-Droid
▪ 5G Proxy Client（Android 客戶端）：GitHub Releases / F-Droid
▪ NetRedirector（Windows 客戶端）：GitHub Releases（解壓即用，需管理員）
全部 MIT 開源，可自行從原始碼建置。

小提醒：F-Droid 是從原始碼重建，排隊建置要 1～2 週，急著用請抓 GitHub Releases。

有問題或想許願都歡迎留言，能重現的 bug 我會修。

---

## 貼文時要換成超連結的網址

| 文字 | 網址 |
|---|---|
| 5G Proxy Pro GitHub Releases | https://github.com/tokyoxpa3/5G-Proxy-Pro/releases/latest |
| 5G Proxy Pro F-Droid | https://f-droid.org/packages/com.tokyoxpa3.androidproxy/ |
| 5G Proxy Client GitHub Releases | https://github.com/tokyoxpa3/5G-Proxy-Client/releases/latest |
| 5G Proxy Client F-Droid | https://f-droid.org/packages/com.tokyoxpa3.socksclient/ |
| NetRedirector GitHub Releases | https://github.com/tokyoxpa3/NetRedirector/releases/latest |

（論壇編輯器若不給貼 Markdown 連結，選取文字後按超連結按鈕貼上即可。）

---

## 留言區回覆模板

**Q1：我照做了，可是測速還是很慢？**
先做 30 秒判別：把下載 / 更新暫停，只開一個網頁測速。
▪ 速度正常 → 是那個程式沒走代理（系統代理管不到它），Windows 請用 NetRedirector 對該進程建規則、協議選 ALL。
▪ 一樣慢 → 是門號被降速了。電信商限的是整個門號，不是單條連線，換什麼代理都一樣。看一下這個月的熱點 / 流量額度是不是已經用完。

**Q2：遊戲 / 啟動器 / 更新不吃系統代理怎麼辦？**
系統代理是自願遵守的約定，只管 TCP，遊戲啟動器多半自己寫網路層，根本不看那個設定。Windows 上要用 NetRedirector 的驅動層規則（Monitor 分頁右鍵建規則，協議 ALL）。macOS 沒有等價物，只能用 Proxifier 類工具且 UDP 支援有限。

**Q3：截圖 / 報告要貼什麼？**
照第六區的格式貼：機型 / ROM / 電信商 / 情境 / 症狀，加上 Pro 環境檢查的「背景執行」「客戶端連線介面」兩行與 Freeze / LanBind。這兩行可以直接分出「App 被凍結」還是「熱點被關掉」，不用猜。

**Q4：F-Droid 怎麼還是舊版？**
F-Droid 是從原始碼重建，排隊建置一輪約 2～2.5 天、上架常要 1～2 週；手機端也要手動按更新拉新索引。急用抓 GitHub Releases 的簽章 APK 即可。

**Q5：為什麼不能透明接管、一定要設代理？**
Android 只有 VpnService 能接管整台裝置，而 Pro 要同時被 Client 連進來（一支手機只有一個 VpnService 槽位）。所以分工是：Pro 只做「出口」，要整台走的人用 Client，要單一程式走的人用 NetRedirector。這也是它能在同一支手機上 Pro + Client 並存的原因。

---

## 發佈後可選的延伸（低調做，不要洗版）

- Mobile01 已有回覆串（1.9.x 診斷）可作為「實測回饋」的佐證，不必另開新帖。
- 不要在別的專案 Issue / PR 底下貼自家連結。
