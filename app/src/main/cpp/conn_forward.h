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
 * ⚠️ **只套用在低速規則**。速率崩塌規則不需要它：那條要求「曾經 >=128KB/2s」
 * 的歷史峰值，新建連線根本還沒有峰值，自然不會觸發。
 */
#define CONN_STALL_LOWRATE_GRACE_SEC 10

/* ================= 速率崩塌（rate collapse）判定 =================
 *
 * 為什麼還需要第三條規則（2026-12-09 實測）：
 * 有一類連線**兩邊都躲過**——
 *   - 它每 50 秒只擠出 5~6 KB，2 秒窗口永遠達不到 32KB ⇒ 低速規則的門檻不過，
 *     conn_stall_expired() 直接 return 0；
 *   - 它每 50 秒就擠一次，把 IDLE_TIMEOUT_SEC(300s) 的閒置計時器反覆重置。
 * 結果：**只要一條連線每 5 分鐘內擠出幾 KB，它就能永久存活**。
 * 實測 `2001:ee0:2801:bd:fff0::1` 存活一小時、累計停滯 1463 秒、只搬了 175 KB
 * （約 120 B/s），NR 端看到的就是「這條連線卡了 48~65 秒、恢復、又卡」。
 *
 * 判法：拿它**自己的歷史峰值**當基準，而不是固定的絕對值。曾經跑到
 * >= 128KB/2s（≈64KB/s）代表它有真實資料需求，之後掉到峰值的 1/8 以下
 * 且已經 8 秒沒有進展 ⇒ 出口不是「慢」而是「近乎死」。
 *
 * 峰值有 TTL：太久以前的峰值不代表現在的期待（避免把「曾經下載過大檔、
 * 之後正常閒置」的連線誤殺）。TTL 取 120 秒，大於實測的 50~65 秒滴流週期，
 * 又遠小於 IDLE_TIMEOUT。
 *
 * ⚠️ 同樣必須搭配 `t2c_len == 0`：客戶端自己沒在讀時 last_progress 也會停，
 * 那是 backpressure 不是出口故障。
 */
#define CONN_STALL_COLLAPSE_SEC         8
#define CONN_STALL_COLLAPSE_PEAK_BYTES  (128ULL * 1024ULL)
#define CONN_STALL_PEAK_TTL_SEC         120
#define CONN_STALL_COLLAPSE_DIVISOR     8

/* 回 1 表示出口已停滯、應回收該連線。純函式，無 socket / epoll 依賴。
 * window_bytes 是「呼叫端掃描間隔內的增量」——高速規則傳 5 秒窗口，
 * 低速規則傳 2 秒窗口，函式本身不假設間隔。 */
int conn_stall_expired(time_t now, time_t last_progress,
                       uint64_t prev_window_bytes, int stall_sec,
                       uint64_t min_bytes);

/* 回 1 表示「曾經很快、現在近乎死」，應回收該連線。純函式。
 *
 * 與 conn_stall_expired() 的分工：那支用**固定絕對門檻**判斷「剛才很快、現在停了」；
 * 這支用**連線自己的歷史峰值**判斷「剛才很快、現在掉到極慢但仍在前進」——
 * 後者是絕對門檻抓不到的（每次只擠幾 KB，永遠達不到 min_bytes）。
 *
 *   window_bytes 最近一個非零 2 秒窗口的增量（不是本窗口，本窗口可能是 0）
 *   peak_bytes   最近 CONN_STALL_PEAK_TTL_SEC 秒內的最大窗口增量
 *   peak_time    該峰值的時間戳；0 表示還沒有峰值
 */
int conn_stall_collapsed(time_t now, time_t last_progress,
                         uint64_t window_bytes, uint64_t peak_bytes, time_t peak_time);

/* 回 1 表示「連線還太新，低速停滯規則不該評估它」。純函式。
 *
 *   created_at  建連時刻（連線整個生命週期內不變；0 表示未知）
 *   grace_sec   寬限秒數；<=0 表示不啟用寬限
 *
 * created_at == 0 時回 0（不保護）—— 保持舊行為，避免欄位沒初始化時
 * 所有連線永遠不被判定。now < created_at（系統時鐘被往回調）時回 1，
 * 寧可少砍一條也不要誤殺。 */
int conn_in_grace_period(time_t now, time_t created_at, int grace_sec);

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
