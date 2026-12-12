#ifndef CONN_FORWARD_H
#define CONN_FORWARD_H

#include <stdint.h>
#include <time.h>

/*
 * 連線資料轉發（data-forwarding）狀態機的純決策邏輯（零 socket / epoll / JNI 依賴）。
 *
 * 從 simple-socks5.c 的 worker 事件迴圈抽離，鎖住兩處最易回歸的判斷：
 *  1. 事件興趣遮罩（level-triggered epoll 何時該 arm / 何時該 disarm）——
 *     判斷錯誤會造成熱迴圈（對端已半關閉仍持續 arm EPOLLRDHUP/EPOLLIN）或漏收事件。
 *  2. 半關閉（FIN）grace 期——決定了 CLOSE_WAIT 連線何時被回收，判斷錯誤會讓
 *     fd 堆積（等不到 keep-alive target 的 FIN）或過早切斷最後一批回應。
 *
 * 抽象事件位元刻意不 include epoll 標頭，使本模組能在 host（MinGW / Linux gcc）
 * 直接單元測試；simple-socks5.c 端以 map_fwd_to_epoll 做機械映射。
 */

/* 抽象事件興趣位元：對應 epoll 的 EPOLLIN / EPOLLOUT / EPOLLRDHUP 語意。
 * 低 8 位元僅用 3 個位元，與 conn_state.h 的 CONN_EV_TARGET_FLAG（bit31）錯開。 */
#define CONN_FWD_RDHUP (1u << 0)
#define CONN_FWD_IN    (1u << 1)
#define CONN_FWD_OUT   (1u << 2)

/* 半關閉 grace 期（秒）：對端送 FIN 後再保留此秒數，讓緩衝中的最後一批
 * 資料排空。HTTP keep-alive 的 target 不會發 FIN，若無限期等待會堆積
 * 數百條 CLOSE_WAIT 耗盡 fd。 */
#define CONN_FWD_GRACE_SEC 2

/* 計算 client / target 兩個 fd 各自應 arm 的事件興趣遮罩。
 * 這是 update_conn_events 的決策核心，直接決定 level-triggered epoll 是否
 * 進入熱迴圈（對端已半關閉時仍持續 arm RDHUP/IN 會反覆觸發）。
 * 純函式、只讀不寫；輸出為 CONN_FWD_* 位元組合。
 *   closed       連線已進入關閉流程 → 輸出全 0（不 arm 任何事件）
 *   client_eof   客戶端已 FIN（半關閉，停止再讀 client → client 不需 IN）
 *   target_eof   目標端已 FIN（半關閉，停止再讀 target → target 不需 RDHUP/IN）
 *   c2t_pending  緩衝尚有 client→target 資料待送出（非 0）
 *   t2c_pending  緩衝尚有 target→client 資料待送出（非 0）
 * 輸出 *client_ev / *target_ev（可為 NULL 表示該側不需要）。 */
void conn_forward_interest(int closed, int client_eof, int target_eof,
                           int c2t_pending, int t2c_pending,
                           uint32_t *client_ev, uint32_t *target_ev);

/* 半關閉 grace 期是否屆滿：eof_since==0（尚未 FIN）回 0；
 * 否則 now - eof_since >= grace 回 1。client 與 target 兩條路徑共用此函式，
 * 確保 5 秒掃描與事件迴圈內的回收判定永遠一致、不會各自漂移。 */
int conn_forward_grace_expired(time_t now, time_t eof_since, time_t grace);

/* [2026-12-04] 半關閉後「該不該回收」的完整判定：grace 屆滿 **且** 最近 grace
 * 秒內沒有任何實際進展（last_progress 太舊；0 表示從未進展）。
 *
 * 為什麼不能只看時間：對端 FIN 之後，我們可能還在把緩衝區裡的資料推給客戶端
 * （大 body + 慢速客戶端）。那種連線每秒都在前進，只是走得慢；用固定 2 秒砍掉
 * 它，客戶端會拿到乾淨的 EOF 卻少了一截 body —— 完全沒有錯誤訊息，最難查的
 * 那種。反過來說，真正卡住的連線（keep-alive target、客戶端不再讀）last_progress
 * 不會前進，仍然在 2 秒後被回收，CLOSE_WAIT 的防護沒有被削弱。 */
int conn_forward_eof_reap(time_t now, time_t eof_since, time_t last_progress, time_t grace);

/* ================= 出口停滯（stall）判定 =================
 *
 * 為什麼需要：電信端在核心網側換出口（NAT 重綁、PGW/UPF 錨點遷移）時，
 * Android framework 不會給任何回呼，舊 TCP 連線也收不到 FIN/RST。封包被
 * 中途的 NAT 丟棄，kernel 持續重傳並指數退避，使用者看到的就是「沒斷線但
 * 極慢」，要等 IDLE_TIMEOUT_SEC(300s) 才回收。
 *
 * 為什麼不能只看「N 秒無流量」：HTTP keep-alive、SSE、長輪詢、遊戲長連線
 * 本來就可能長時間沒有資料，用無流量判定會把它們整批誤殺。
 *
 * 判定的三個條件（缺一不可）：
 *   1. 這條連線曾經有過實際轉發（last_progress != 0）
 *   2. 上一個 5 秒窗口的流量 >= min_bytes（剛才還在做高速傳輸）
 *   3. 距離最後一次實際轉發 >= stall_sec（之後完全沒有進展）
 *
 * 條件 2 是防誤殺的核心：門檻設在 1MB/5s（≈200KB/s）之後，遊戲、SSE、
 * keep-alive、語音這類低速連線永遠達不到，只有「剛才還在做高速下載、
 * 突然完全停」才會被判定。因此可以安全地對單條連線動手，不需要連坐
 * 其他健康連線。
 *
 * 參數刻意保守（30 秒 + 1MB）：誤殺一條正在連線中的遊戲，比讓一條下載
 * 多卡 30 秒嚴重得多。代價是低速下載（<200KB/s）停滯時仍會退回 300 秒
 * 的 IDLE_TIMEOUT —— 這是刻意接受的取捨。 */
#define CONN_STALL_SEC 30
#define CONN_STALL_MIN_BYTES (1024ULL * 1024ULL)

/* ================= 低速出口停滯（low-rate stall）判定 =================
 *
 * 為什麼需要第二組門檻（2026-12-09）：上面那組是為「剛才還在做高速下載」
 * 設計的（1MB/5s ≈ 200KB/s）。**影片串流正好被它排除**——1080P 只需
 * 約 60KB/s，5 秒窗口只有約 300KB，永遠達不到 1MB，於是
 * conn_stall_expired() 連評估都不會評估，卡住的串流只能等
 * IDLE_TIMEOUT_SEC(300s) 才回收。使用者看到的「取流很慢、一直轉圈」就是
 * 這 300 秒。
 *
 * 實機證據（2026-12-08/09）：單條 flow 在蜂巢路徑上會獨立黑洞 4~20 秒
 * （同一時刻其他 flow 完全正常），而 app 的健康檢查看的是「總流量」，
 * 因此永遠不會發現。
 *
 * 這組門檻用 2 秒窗口 + 4 秒無進展：對「穩定在收資料、突然完全停住」的
 * 中低速連線生效，偵測延遲 4~6 秒（掃描每 2 秒一次）。誤殺風險由
 * 「2 秒窗口內必須有 >=32KB 實際進展」把關——HTTP keep-alive、SSE、
 * 長輪詢、遊戲心跳都達不到，只有真的在搬資料的連線才會被判定。
 * 真被誤殺時客戶端下一個 Range 請求就會補回來，代價遠小於卡 300 秒。
 */
#define CONN_STALL_LOWRATE_SEC        4
#define CONN_STALL_LOWRATE_MIN_BYTES  (32ULL * 1024ULL)

/* ================= 新建連線的寬限期（2026-12-09） =================
 *
 * 低速規則的判定是「2 秒窗口搬了 >=32KB，然後 4 秒沒動靜」。這個條件對
 * **剛建立的連線**是錯的，原因有兩個，都不涉及出口故障：
 *
 *  1. TCP slow start：連線頭幾秒的視窗還在指數成長，2 秒內搬 30~80KB 是
 *     正常的起步速度，接著短暫停頓等下一個視窗也很正常。
 *  2. 首個回應的等待：伺服器收到請求後要處理才回（動態 API、資料庫查詢、
 *     甚至只是 TLS session ticket 的往返）。這段時間 last_progress 當然
 *     不會動 —— 因為根本還沒有資料可搬。
 *
 * 少了這道保護，一條「剛建立、搬了 40KB、伺服器要想 5 秒」的連線會被當成
 * 出口死掉而 RST，客戶端重連後**再等一次**，比什麼都不做更慢。
 *
 * 取 10 秒：大於實測的首回應 p99（約 0.6 秒）一個數量級以上，也涵蓋
 * slow start 的爬升期；同時遠小於 IDLE_TIMEOUT_SEC(300)，真黑洞的連線
 * 仍會在 10 + 4 秒內被回收。
 *
 * ⚠️ **只套用在低速規則**。低碼率規則不需要它：那條要求 6 個非零窗口
 * （≈12 秒持續供給）才承認「這條連線在串流」，本身就已經涵蓋了 slow start
 * 與首個回應的等待期，再擋一次只是重複。
 */
#define CONN_STALL_LOWRATE_GRACE_SEC 10

/* ================= 低速規則的「武裝」必須會過期（2026-12-12 / 1.9.2） =================
 *
 * 上面那條規則有第二個失效方向，2026-12-12 由「POE2 進選角畫面不到 15 秒就斷線」
 * 追出來：門檻用的 `dl_fast_window_bytes` 在「本窗口沒有位元組」時**刻意不清零**
 * （保留停止前那個窗口的速度，見 .c 的欄位說明）。結果是一條連線只要曾經出現
 * 過一次 >=32KB/2s 的爆量，就**永久處於武裝狀態** —— 之後任何 4 秒下行靜默
 * （而 10 秒寬限早在建連第 10 秒就到期了）都會被判定成出口死亡並 RST。
 *
 * 實際形狀：選角畫面載入角色／資源（爆量）→ 伺服器沉默等你選人 → 第 12 秒被砍。
 * 串流結束後的空窗、暫停中的影片、停在選單的遊戲，全都是同一個形狀。
 *
 * 正確語意是「**剛才**還很快、現在停了」，不是「**曾經**很快」。所以判定時必須
 * 同時問「那個爆量窗口是什麼時候發生的」：超過 CONN_STALL_LOWRATE_ARM_SEC 就
 * 視為過期，這條連線此刻是閒置而不是停滯，交給 starved(20s) 的基線規則處理。
 *
 * 取 6 秒 = 判定靜默(4s) + 一個 2 秒掃描週期的餘裕：真正的黑洞（爆量後立刻停）
 * 一定落在窗口內，不會因為這道閘門而漏殺。
 */
#define CONN_STALL_LOWRATE_ARM_SEC 6

/* ================= 低碼率停滯（starved）判定 =================
 *
 * 第三條規則要補的洞（2026-12-09）：低速規則要求「2 秒窗口 >= 32KB」，
 * 也就是 >= 16KB/s。於是 16~128 kbps 這一整段成了真空帶 ——
 * 96 kbps 的音樂、語音通話、低碼率影片，**任何一條規則都不會評估它們**，
 * 死掉只能等 IDLE_TIMEOUT_SEC(300s)。使用者看到的就是「音樂突然停住、
 * 要等五分鐘才自己恢復」。
 *
 * 為什麼不能沿用「峰值」當基準（舊的 collapse 規則）：
 *
 *  1. 峰值門檻設在 128KB/2s（≈64KB/s），低碼率串流**永遠達不到** ⇒
 *     這條規則對它們連評估都不會評估，等於不存在。
 *  2. 峰值有 TTL(120s)，過期後會被「下一個非零窗口」重設。滴流週期大於
 *     TTL 的殭屍連線因此把自己的峰值重設成幾 KB，從此永久豁免 ——
 *     正好與設計意圖相反。
 *
 * 兩者的根因相同：**用「歷史最大值」代理「持續供給」**。正確的東西是
 * 基線（baseline）= 最近 CONN_STALL_STARVED_SAMPLES 個**非零**窗口的平均。
 * 它同時解決兩件事：
 *   - 低碼率也有基線：12KB/s 的音訊，每個 2 秒窗口 24KB，基線就成立；
 *   - 基線隨新樣本自然滑動，不需要 TTL 這個補丁。
 *
 * 為什麼**沒有**比例門檻（原本設計裡的「窗口 < 基線/4」）：
 * 那個條件對本規則要處理的形狀恆不成立，寫了就是死碼。呼叫端傳的
 * 「最後一個非零窗口」在連線**穩定然後突然死**時等於基線（12KB/s 的音訊
 * 死掉時，最後窗口 24KB、基線也是 24KB ⇒ 比值 1）。比例門檻只對
 * 「先退化再死」（100KB → 5KB）有意義，那是舊 collapse 規則的場景。
 * 低碼率串流沒有退化過程，唯一能分辨「閒置」與「死了」的訊號就是
 * **靜默多久**，所以這條規則只有靜默門檻。
 *
 * 靜默門檻取 20 秒的理由：
 *   - 15 秒太激進：緩衝較大的播放器還在正常播，誤殺的代價是一次重連。
 *   - 30 秒太保守：10~30 秒的播放器緩衝通常已經見底，使用者早就察覺卡了。
 *   - 20 秒：緩衝通常見底、使用者剛開始察覺，留了足夠的暫停/切集餘裕。
 *
 * 已知代價（刻意的取捨）：**暫停中的影片、停在選單的遊戲**，連線本來
 * 就是閒置的，現在 300 秒才回收，改完 20 秒就回收。它們與「死掉」在
 * 位元組層面完全無法區分。代價是客戶端重連一次，不是丟資料。
 *
 * ⚠️ 同樣必須搭配 `t2c_len == 0`（見呼叫端）：客戶端自己沒在讀時
 * last_progress 也會停，那是 backpressure 不是出口故障。
 */
#define CONN_STALL_STARVED_SEC         20
#define CONN_STALL_STARVED_MIN_BYTES   (4ULL * 1024ULL)   /* 基線門檻 ≈ 2KB/s */
#define CONN_STALL_STARVED_MIN_SAMPLES 6                  /* ≈12 秒持續供給 */
#define CONN_STALL_STARVED_SAMPLES     8                  /* 環形緩衝容量 */

/* ================= 窗口的方向語意（2026-12-09） =================
 *
 * 以下三支判定傳入的 last_progress 與 window **必須是同一個方向的**，
 * 而且必須是**下行（target→client）**。這不是風格問題，是兩個實際缺陷的根因：
 *
 *  1. 誤殺：舊版把上下行加在同一個 total_bytes。搬完 190 KB 之後客戶端回一個
 *     200 bytes 的 ACK，那個 200 就變成「最近一個窗口」，比值判定於是被騙成
 *     「掉到峰值的 1/950」⇒ 8 秒後 RST 一條完全健康的連線。遊戲換圖、
 *     關卡載入、分頁 API 都會踩到。
 *  2. 漏殺（更隱蔽）：last_progress 被上行刷新。客戶端每秒送一個小心跳，
 *     就算下行已經全死，now - last_progress 也永遠到不了 4 秒 / 8 秒 ⇒
 *     這條連線永遠不被判定；而 last_active 同樣被心跳刷新 ⇒ 連 300 秒
 *     閒置都等不到。實務形狀就是「遊戲卡住但連線看起來活著」。
 *
 * 因此呼叫端必須傳 last_dl_progress（只在真的把位元組推給客戶端時刷新），
 * 窗口與峰值也必須只用下行位元組累計。上行的活性由 last_progress（任何方向）
 * 負責 —— 那是給半關閉 grace 用的，兩者不可混用。
 *
 * ⚠️ 純上行流量（螢幕分享、雲端備份）因此不受這三條規則保護，只能靠閒置
 * 逾時。這是刻意的取捨：這條鏈路的失效模式是「下行停止」，而為上行再複製
 * 一整套窗口會讓狀態翻倍、誤殺面也翻倍。
 */

/* 回 1 表示出口已停滯、應回收該連線。純函式，無 socket / epoll 依賴。
 * window_bytes 是「呼叫端掃描間隔內的增量」——高速規則傳 5 秒窗口，
 * 低速規則傳 2 秒窗口，函式本身不假設間隔。 */
int conn_stall_expired(time_t now, time_t last_progress,
                       uint64_t prev_window_bytes, int stall_sec,
                       uint64_t min_bytes);

/* 這個「>=min_bytes 的窗口」還算新鮮嗎？純函式。
 *
 * 用途：授權任何「因為剛才還很快、所以現在應該是壞了」的快速回收。
 * 三種回 0：窗口從未發生（window_at == 0）、窗口太小、窗口太舊（> arm_sec）、
 * 以及時鐘倒退。
 *
 * [2026-12-12] 抽出來的原因是同一個閘門有兩個使用者：低速規則與黑洞判定。
 * 少了它，兩者都會把「**曾經**很快」當成「**剛才**很快」—— 前者讓選角畫面
 * 在第 12 秒被砍，後者讓 333 bytes 的閒置連線被當成路徑黑洞。
 */
int conn_window_is_fresh(time_t now, time_t window_at, uint64_t window_bytes,
                         uint64_t min_bytes, int arm_sec);

/* 低速規則的完整判定（含「武裝必須是新鮮的」這道閘門）。純函式。
 *
 *   window_at      那個 >=min_bytes 的非零窗口發生的時刻（0 = 從未有過）
 *   window_bytes   該窗口的位元組數（呼叫端保留「停止前那個窗口」，不清零）
 *
 * 與 conn_stall_expired() 的差別只有一點：那個函式不知道窗口是什麼時候的，
 * 所以對「曾經快、現在閒置」的連線會永遠判定成立。這支補上時間維度。
 *
 * 回 0 的三種情況：窗口從未發生、窗口已過期（> ARM_SEC）、時鐘倒退。
 */
int conn_stall_lowrate(time_t now, time_t last_progress, time_t window_at,
                       uint64_t window_bytes, int stall_sec, uint64_t min_bytes);

/* 回 1 表示「這條連線本來穩定在收資料，現在停了」，應回收該連線。純函式。
 *
 * 與 conn_stall_expired() 的分工：那支用**固定絕對門檻**（32KB/2s）判斷
 * 「剛才還算快、現在停了」；這支用**這條連線自己的基線**判斷「本來穩定在
 * 收（哪怕是低碼率），現在停了」—— 後者是絕對門檻抓不到的，因為低碼率
 * 串流一輩子都過不了 32KB/2s。
 *
 *   baseline_bytes  最近 N 個非零 2 秒窗口的平均（呼叫端維護，見 .c 的環形緩衝）
 *   samples         已累積的樣本數；< MIN_SAMPLES 時視為「還沒有足夠證據」
 *
 * 兩道防誤殺：
 *   - samples 不足 ⇒ 不判定。要有 ≈12 秒的持續供給才承認「這條連線在串流」，
 *     HTTP keep-alive、長輪詢、單次大檔下載都不會累積到 6 個非零窗口。
 *   - baseline < 4KB（≈2KB/s）⇒ 不判定。遊戲心跳（幾百 bytes）、SSE 單事件
 *     （1~2KB）落在這裡，不能砍。
 *
 * 沒有比例門檻，理由見上面的常數說明。
 */
int conn_stall_starved(time_t now, time_t last_progress,
                       uint64_t baseline_bytes, int samples);

/* ================= 出口停滯的 TCP_INFO 分流（2026-12-10 / 1.8.7） =================
 *
 * 上面兩條規則（low-rate 4 秒、starved 20 秒）有一個共同的盲點：它們只看
 * 「有沒有位元組進來」，分不出這兩件事 ——
 *
 *   (a) 有資料在飛、但收不到 ACK  → 路徑真的黑洞（NAT 重綁、錨點遷移、蜂巢掉包）
 *   (b) 根本沒有資料在飛（對端沒送）→ 連線健康，只是對方在處理或暫時沒內容
 *
 * 對 (a) 我們該「更快砍」（現在要 4~20 秒）；對 (b) 我們不該砍 —— 砍了只換來
 * 一次重連，而這條鏈路的 RTT 約 240ms，重連 = TCP 0.24s + TLS 0.24s +
 * slow start ≈1.2s，**比等它自己恢復更慢**。實測 2 小時 15 分裡 65 次
 * low-rate 回收、其中位數窗口 207KB/2s ≈ 1080P 碼率，正是打在影片上的。
 *
 * 分辨方法：對 target socket 取 `getsockopt(TCP_INFO)`。
 *
 *   unacked > 0 且 last_ack >= 3s  → 有段在飛卻 3 秒收不到任何 ACK ⇒ 真黑洞
 *   unacked == 0 且 notsent == 0   → 沒有任何東西在飛 ⇒ 對端沒送，不因靜默回收
 *   其餘（unacked > 0 但 ACK 新鮮、或欄位不可信）→ 沒有證據，交回舊規則
 *
 * 為什麼 3 秒：Linux 的 delayed ACK 上限 500ms，加上蜂巢 RTT 240ms 的抖動，
 * 正常連線不會有 3 秒的 ACK 空窗。取 3 秒比現行 low-rate(4s) 更快，同時
 * 遠大於任何正常的 ACK 延遲。
 *
 * ⚠️ 這支只回答「能不能確定」，不負責「該不該砍」：PEER_IDLE 仍然會落到
 * starved(20s) 的兜底 —— 20 秒靜默已經超出任何播放器緩衝能吸收的範圍，
 * 那時重連是唯一剩下的手段。
 */

/* tcp_info 的可攜快照。刻意不 include <linux/tcp.h>：本模組要在 host
 * （MinGW / Linux gcc）直接編譯測試，欄位由呼叫端從真正的 struct tcp_info 填。 */
typedef struct {
    int      valid;       /* 0 = getsockopt 失敗／欄位不可信 ⇒ 只能用舊規則 */
    uint32_t unacked;     /* tcpi_unacked：已送出、尚未被 ACK 的段數 */
    uint32_t notsent;     /* tcpi_notsent_bytes：還在送佇列、尚未送出的位元組 */
    uint32_t last_ack_ms; /* tcpi_last_ack_recv：距最後一次收到 ACK 的毫秒數 */
    uint32_t retrans;     /* tcpi_total_retrans：累計重傳段數（只記錄，不參與判定） */
    uint32_t rtt_us;      /* tcpi_rtt：平滑 RTT（微秒，只記錄） */
} conn_tcpinfo_t;

/* conn_classify_stall() 的三態結果。 */
#define CONN_PROBE_UNKNOWN   0  /* 沒有 tcp_info 證據 → 交回舊規則 */
#define CONN_PROBE_BLACKHOLE 1  /* 有資料在飛卻收不到 ACK → 立刻回收 */
#define CONN_PROBE_PEER_IDLE 2  /* 沒有資料在飛 → 對端沒送，不因靜默回收 */

/* ACK 空窗門檻（毫秒）：超過這個值還沒收到 ACK，且仍有未確認的段 ⇒ 真黑洞。 */
#define CONN_BLACKHOLE_ACK_MS 3000

/* 回傳 CONN_PROBE_*。純函式，無 socket 依賴。
 *
 * ti 為 NULL 或 ti->valid == 0 ⇒ CONN_PROBE_UNKNOWN（呼叫端沿用舊規則）。
 * 順序很重要：先判 BLACKHOLE 再判 PEER_IDLE —— 有段在飛時 unacked > 0，
 * 兩個條件不可能同時成立，但先判黑洞可讓「unacked>0 且 ACK 新鮮」明確落到
 * UNKNOWN 而不是被誤認為 PEER_IDLE。 */
int conn_classify_stall(const conn_tcpinfo_t *ti);

/* 回 1 表示「連線還太新，低速停滯規則不該評估它」。純函式。
 *
 *   created_at  建連時刻（連線整個生命週期內不變；0 表示未知）
 *   grace_sec   寬限秒數；<=0 表示不啟用寬限
 *
 * created_at == 0 時回 0（不保護）—— 保持舊行為，避免欄位沒初始化時
 * 所有連線永遠不被判定。now < created_at（系統時鐘被往回調）時回 1，
 * 寧可少砍一條也不要誤殺。 */
int conn_in_grace_period(time_t now, time_t created_at, int grace_sec);

/* ================= 掃描時鐘跳變防護（2026-12-09） =================
 *
 * 所有逾時判定用的 now 都來自 time(NULL)，也就是 CLOCK_REALTIME。手機在
 * 離線一段時間後重新對時、或使用者手動改時間，這個值會**跳躍**，而所有
 * 停滯判定都只看相對差：
 *
 *  - 往前跳（例如 +3600 秒）：每一條連線的 now - last_progress 同時變成
 *    3600 秒以上 ⇒ 一輪掃描內把**所有**連線判成停滯並全部 RST。使用者看到
 *    的是「整個代理突然全部斷線」，而日誌裡每一條都寫著合理的停滯秒數。
 *  - 往回跳：now - last_check 變成負數 ⇒ 掃描條件 `>= 5` 永遠不成立，
 *    停滯與閒置判定一起停擺，直到時鐘追上原本的值。
 *
 * worker 迴圈由 epoll_wait 的 2000 ms 逾時驅動，正常情況下兩次迭代的間隔
 * 遠小於 CONN_CLOCK_JUMP_TOL_SEC，因此「間隔超過容忍值」可以可靠地判定為
 * 時鐘跳變，而不是負載造成的延遲。
 *
 * 處置：把每一條連線的時間戳整體平移同一個 delta（保留正負號），
 * 這樣所有相對差不變 ⇒ 判定結果與跳變前一致；同時平移掃描節奏的
 * last_check 基準，避免跳變後立刻觸發一輪掃描或永久停擺。
 *
 * ⚠️ 小幅度跳變（< 容忍值）不處理是刻意的：NTP 的微調本來就落在這個範圍，
 * 而且幾十秒的誤差只會讓少數連線早幾十秒被回收 —— 那些連線本來也會被回收。
 * 真正致命的是「一次跳幾千秒把全部連線殺光」，那是本防護的目標。
 */
#define CONN_CLOCK_JUMP_TOL_SEC 30

/* 回 1 表示 raw 與 prev 的差距超過容忍值（時鐘跳變），並把帶正負號的
 * 平移量寫入 *out_delta（可為 NULL）。prev <= 0 表示還沒有基準，回 0。
 * 純函式，無 socket / epoll 依賴。 */
int conn_clock_jump_delta(time_t raw, time_t prev, int tol_sec, long long *out_delta);

/* ================= 關閉模式：FIN 還是 RST =================
 *
 * 1.8.0 為了避免「換 IP 後把幾 MB 送不出去的資料留成 orphan 重傳 120 秒」，
 * 讓 conn_finalize 一律走 close_discard（SO_LINGER(0) → RST）。但 RST 是
 * 「丟棄」語意，對**正常完成**的連線是錯的：
 *
 *  - 判斷依據用的是 TIOCOUTQ，而 Linux 的 TIOCOUTQ = write_seq - snd_una，
 *    也就是「**尚未被 ACK**」的位元組，不是「尚未送出」。
 *  - 經蜂巢轉發時 RTT 動輒數十毫秒，回應寫入後立刻 close，ACK 不可能已經
 *    回來 ⇒ outq 幾乎**恆大於 0** ⇒ 幾乎每一條正常完成的連線都被 RST。
 *  - 對端（Windows 尤其）收到 RST 會丟棄接收緩衝區裡尚未讀出的資料，於是
 *    「讀到 EOF 才算完成」的客戶端會掉尾巴；NR 的查 IP 就是這樣被判失敗。
 *
 * 正確的分法不是看佇列，而是看**為什麼關閉**：
 *  - 正常完成（target FIN、grace 屆滿、全部資料已寫進 socket）→ FIN。
 *    資料已在路上，交給核心送完；慢速客戶端也能完整收到。
 *  - 異常中斷（對端錯誤、收送失敗、idle 逾時、出口停滯、服務停止）→ RST。
 *    這些情況下佇列裡的資料永遠送不到，留著只會變成 orphan 重傳。
 *
 * abortive = 0 一律回 0（FIN）；abortive != 0 且佇列非空才回 1（RST）。
 * 佇列為空時 RST 與 FIN 等價，用 FIN 讓對端看到乾淨的 EOF。
 * 純函式，無 socket / epoll 依賴。 */
int conn_forward_should_rst(int abortive, int queued_bytes);

#endif /* CONN_FORWARD_H */
