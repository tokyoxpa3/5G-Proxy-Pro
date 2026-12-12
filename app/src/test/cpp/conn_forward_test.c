/* conn_forward 純函式單元測試：鎖住 worker 資料轉發狀態機的兩個決策核心——
 * 事件興趣遮罩（level-triggered 熱迴圈防護）與半關閉 grace 期（CLOSE_WAIT 回收）。
 * 與 conn_state_test.c 相同，零 Android/JNI/socket/epoll 依賴，host 直接編譯執行。 */
#include "conn_forward.h"

#include <stdio.h>
#include <string.h>

static int g_failures = 0;

#define CHECK(cond) do { \
    if (!(cond)) { \
        printf("FAIL %s:%d  %s\n", __FILE__, __LINE__, #cond); \
        g_failures++; \
    } \
} while (0)

/* 一次檢查事件興趣遮罩的完整輸出（比對 client 與 target 兩側）。 */
static void check_interest(int closed, int ceof, int teof, int c2t, int t2c,
                           uint32_t exp_c, uint32_t exp_t) {
    uint32_t c = 0xdead, t = 0xdead;
    conn_forward_interest(closed, ceof, teof, c2t, t2c, &c, &t);
    if (c != exp_c) {
        printf("FAIL interest client: closed=%d ceof=%d teof=%d c2t=%d t2c=%d got=%x exp=%x\n",
               closed, ceof, teof, c2t, t2c, c, exp_c);
        g_failures++;
    }
    if (t != exp_t) {
        printf("FAIL interest target: closed=%d ceof=%d teof=%d c2t=%d t2c=%d got=%x exp=%x\n",
               closed, ceof, teof, c2t, t2c, t, exp_t);
        g_failures++;
    }
}

#define RDHUP CONN_FWD_RDHUP
#define IN    CONN_FWD_IN
#define OUT   CONN_FWD_OUT

static void test_interest(void) {
    /* 已進入關閉流程：兩側都不 arm 任何事件 */
    check_interest(1, 0, 0, 0, 0, 0, 0);

    /* 閒置（無半關閉、無緩衝待送）：兩側皆 RDHUP|IN（正常雙向待命） */
    check_interest(0, 0, 0, 0, 0, RDHUP | IN, RDHUP | IN);

    /* 客戶端半關閉：client 側完全 disarm（無 RDHUP/IN）——半關閉後 level-triggered
     * EPOLLRDHUP 會持續就緒，持續 arm 會熱迴圈；target 側不變。 */
    check_interest(0, 1, 0, 0, 0, 0, RDHUP | IN);

    /* 目標端半關閉：target 側仍保留 IN（不再 arm RDHUP，否則 level-triggered
     * RDHUP 反覆觸發 = 熱迴圈）。[2026-12-04] IN 必須留著：FIN 只代表對端不再送，
     * 之前已到達的資料還在接收緩衝區裡，不讀就永遠丟了（大 body + 慢速客戶端
     * 會掉尾巴，且完全沒有錯誤訊息）。client 側不變。 */
    check_interest(0, 0, 1, 0, 0, RDHUP | IN, IN);

    /* 兩側皆半關閉：client 側全 disarm；target 側保留 IN（理由同上） */
    check_interest(0, 1, 1, 0, 0, 0, IN);

    /* t2c 緩衝有待送資料（target→client）：client 加 OUT；target 因 t2c 非空
     * 停止再讀（無 IN），也無 c2t 待送故無 OUT */
    check_interest(0, 0, 0, 0, 1, RDHUP | IN | OUT, RDHUP);

    /* c2t 緩衝有待送資料（client→target）：client 因 c2t 非空停止再讀（無 IN）；
     * target 加 OUT（可寫給 target） */
    check_interest(0, 0, 0, 1, 0, RDHUP, RDHUP | IN | OUT);

    /* 雙向緩衝皆有待送資料：兩側都只有 OUT（皆停止再讀） */
    check_interest(0, 0, 0, 1, 1, RDHUP | OUT, RDHUP | OUT);

    /* 客戶端半關閉 + t2c 待送（最後一批回應回給已 FIN 的 client）：
     * client 只剩 OUT（不再 arm RDHUP/IN），target 側不變 */
    check_interest(0, 1, 0, 0, 1, OUT, RDHUP);

    /* 目標端半關閉 + c2t 待送（半關閉的 target 仍可接收，排空剩餘 c2t；
     * target 側仍有 IN 以便讀完 FIN 前已到達的資料） */
    check_interest(0, 0, 1, 1, 0, RDHUP, IN | OUT);
}

static void test_interest_null_outputs(void) {
    /* 輸出指標為 NULL 時不得寫壞記憶體（防禦路徑） */
    conn_forward_interest(0, 0, 0, 0, 0, NULL, NULL);
    conn_forward_interest(1, 1, 1, 1, 1, NULL, NULL);
}

static void test_grace_expired(void) {
    /* 尚未 FIN（eof_since==0）：無論時間差多大都不回收 */
    CHECK(conn_forward_grace_expired(1000, 0, CONN_FWD_GRACE_SEC) == 0);

    /* 未到 grace（差 < grace） */
    CHECK(conn_forward_grace_expired(1000, 999, CONN_FWD_GRACE_SEC) == 0);

    /* 恰好等於 grace（>= 為閉區間）：回收 */
    CHECK(conn_forward_grace_expired(1000, 998, CONN_FWD_GRACE_SEC) == 1);

    /* 超過 grace：回收 */
    CHECK(conn_forward_grace_expired(1000, 900, CONN_FWD_GRACE_SEC) == 1);

    /* grace 為 0 的邊界：只要已 FIN 就回收 */
    CHECK(conn_forward_grace_expired(1000, 1000, 0) == 1);
}

/* [關閉模式] 正常完成必須走 FIN，只有異常中斷才允許丟棄佇列。
 *
 * 回歸案例（2026-12-04）：1.8.0 為了避免 orphan 重傳，讓每條連線都用
 * SO_LINGER(0) 關閉，判定依據是 TIOCOUTQ —— 但 TIOCOUTQ 是「尚未被 ACK」
 * 而不是「尚未送出」。蜂巢 RTT 數十毫秒，回應寫完立刻 close 時 ACK 不可能
 * 已回來，於是幾乎每條正常完成的連線都被 RST，對端（Windows）收到 RST 會
 * 丟棄尚未讀出的資料 ⇒ 讀到 EOF 才算完成的客戶端掉尾巴。 */
static void test_should_rst(void) {
    /* 正常完成：無論佇列還有多少（其實只是還沒 ACK），一律 FIN */
    CHECK(conn_forward_should_rst(0, 0) == 0);
    CHECK(conn_forward_should_rst(0, 1) == 0);
    CHECK(conn_forward_should_rst(0, 65536) == 0);

    /* 異常中斷但佇列已空：RST 與 FIN 等價，選 FIN 讓對端看到乾淨的 EOF */
    CHECK(conn_forward_should_rst(1, 0) == 0);

    /* 異常中斷且佇列非空：丟棄，不留 orphan 在蜂巢上重傳 */
    CHECK(conn_forward_should_rst(1, 1) == 1);
    CHECK(conn_forward_should_rst(1, 1048576) == 1);

    /* 負值（ioctl 失敗時的防禦值）不得被當成「有資料」 */
    CHECK(conn_forward_should_rst(1, -1) == 0);
}

/* [半關閉回收] grace 屆滿「且」期間沒有進展才回收。
 *
 * 回歸案例（2026-12-04）：只看時間會把「慢速客戶端還在收大 body」的連線砍掉，
 * 客戶端拿到乾淨 EOF 卻少一截資料（實測 512KB 只收到 320~425KB）。 */
static void test_eof_reap(void) {
    const time_t G = CONN_FWD_GRACE_SEC;

    /* 尚未 FIN：不回收 */
    CHECK(conn_forward_eof_reap(1000, 0, 0, G) == 0);

    /* grace 未到：不回收（即使沒有任何進展） */
    CHECK(conn_forward_eof_reap(1000, 999, 0, G) == 0);

    /* grace 已到、期間完全沒有進展（keep-alive target / 客戶端不讀）：回收 */
    CHECK(conn_forward_eof_reap(1000, 998, 0, G) == 1);
    CHECK(conn_forward_eof_reap(1000, 900, 900, G) == 1);

    /* grace 已到，但最近 grace 秒內還有實際進展（慢速客戶端仍在收）：不回收 */
    CHECK(conn_forward_eof_reap(1000, 900, 999, G) == 0);
    CHECK(conn_forward_eof_reap(1000, 900, 1000, G) == 0);

    /* 進展停在 grace 邊界上（now - last_progress == grace）：視為已停滯 → 回收，
     * 與 conn_forward_grace_expired 的閉區間語意一致 */
    CHECK(conn_forward_eof_reap(1000, 900, 998, G) == 1);
}

/* [出口停滯] 固定絕對門檻。高速規則（30s/1MB）與低速規則（4s/32KB）共用同一支，
 * 差別只在參數；兩者的門檻語意都是「上一個窗口必須達到 min_bytes 才有資格判定」。 */
static void test_stall_expired(void) {
    const uint64_t LOW = 32ULL * 1024ULL;    /* 低速規則：32KB/2s */
    const uint64_t HIGH = 1024ULL * 1024ULL; /* 高速規則：1MB/5s */

    /* 從未轉發（握手階段）→ 不算停滯 */
    CHECK(conn_stall_expired(1000, 0, 10 * LOW, 4, LOW) == 0);

    /* 上一個窗口沒到門檻 → 本來就是低速/閒置連線，不判定（防誤殺心跳/長輪詢） */
    CHECK(conn_stall_expired(1000, 900, LOW - 1, 4, LOW) == 0);

    /* 剛好達門檻、且已停滿 4 秒 → 判定 */
    CHECK(conn_stall_expired(1000, 996, LOW, 4, LOW) == 1);

    /* 剛好達門檻、但只停了 3 秒 → 不判定 */
    CHECK(conn_stall_expired(1000, 997, LOW, 4, LOW) == 0);

    /* 高速規則：1MB 窗口 + 停 29 秒 → 不判定；停滿 30 秒 → 判定 */
    CHECK(conn_stall_expired(1000, 971, HIGH, 30, HIGH) == 0);
    CHECK(conn_stall_expired(1000, 970, HIGH, 30, HIGH) == 1);

    /* 影片型：60KB/s 的 2 秒窗口（120KB）過了低速門檻，但過不了高速門檻 ——
     * 這正是「舊版對影片永遠不評估」的原因 */
    CHECK(conn_stall_expired(1000, 990, 120ULL * 1024ULL, 4, LOW) == 1);
    CHECK(conn_stall_expired(1000, 990, 120ULL * 1024ULL, 30, HIGH) == 0);
}

/* [武裝過期 2026-12-12] 低速規則必須分得出「**剛才**很快」與「**曾經**很快」。
 *
 * 缺陷現場：POE2 進選角畫面 → 載入角色／資源（一次 >=32KB/2s 的爆量）→
 * 伺服器沉默等你選人 → 建連第 12 秒被 RST（10 秒寬限到期 + 4 秒靜默）。
 * 根因是門檻用的窗口值在「本窗口沒有位元組」時不清零，於是武裝永不過期。
 * 串流結束後的空窗、暫停中的影片、停在選單的遊戲都是同一個形狀。 */
static void test_stall_lowrate(void) {
    const time_t T = 1000000;
    const uint64_t LOW = 32ULL * 1024ULL;
    const uint64_t BURST = 200ULL * 1024ULL;
    const int SEC = CONN_STALL_LOWRATE_SEC;
    const time_t ARM = CONN_STALL_LOWRATE_ARM_SEC;

    /* 從未爆量 → 不判定（心跳、長輪詢、SSE 單事件） */
    CHECK(conn_stall_lowrate(T, T - 10, 0, 0, SEC, LOW) == 0);

    /* 爆量剛發生、靜默已滿 4 秒 → 判定（真黑洞：快完之後立刻停） */
    CHECK(conn_stall_lowrate(T, T - 4, T - 5, BURST, SEC, LOW) == 1);

    /* 邊界：爆量剛好在 ARM 秒之前仍判定；多 1 秒就過期 */
    CHECK(conn_stall_lowrate(T, T - 10, T - ARM, BURST, SEC, LOW) == 1);
    CHECK(conn_stall_lowrate(T, T - 10, T - ARM - 1, BURST, SEC, LOW) == 0);

    /* 選角畫面／閒置選單：爆量在 40 秒前，之後完全靜止 → 不得用低速規則砍 */
    CHECK(conn_stall_lowrate(T, T - 30, T - 40, BURST, SEC, LOW) == 0);

    /* 窗口本身沒過門檻 → 不判定（即使時間新鮮） */
    CHECK(conn_stall_lowrate(T, T - 10, T - 1, LOW - 1, SEC, LOW) == 0);

    /* 時鐘被往回調（now < window_at）→ 不判定 */
    CHECK(conn_stall_lowrate(T, T - 10, T + 5, BURST, SEC, LOW) == 0);

    /* 同一個閘門也用在黑洞判定：窗口太小或太舊就不能授權快速回收。
     * 實測誤判現場是 333 bytes 的閒置連線被當成黑洞（retrans=0）。 */
    CHECK(conn_window_is_fresh(T, T - 1, BURST, LOW, ARM) == 1);
    CHECK(conn_window_is_fresh(T, T - 1, 333, LOW, ARM) == 0);
    CHECK(conn_window_is_fresh(T, T - ARM - 1, BURST, LOW, ARM) == 0);
    CHECK(conn_window_is_fresh(T, 0, BURST, LOW, ARM) == 0);
    CHECK(conn_window_is_fresh(T, T + 5, BURST, LOW, ARM) == 0);
}

/* [低碼率停滯] 基線比對，專門抓 16~128kbps 這段真空帶。
 *
 * 為什麼需要（2026-12-09）：低速規則要求「2 秒窗口 >= 32KB」（16KB/s），
 * 96kbps 的音樂、語音通話、低碼率影片一輩子達不到 ⇒ 沒有任何規則會評估
 * 它們，死掉只能等 IDLE_TIMEOUT_SEC(300s)。
 *
 * 為什麼用基線而不是峰值：峰值門檻 64KB/s 對低碼率串流永遠不成立，而峰值
 * 的 TTL 過期後會被滴流重設成幾 KB —— 兩個失效方向正好互相掩護。
 *
 * 兩道防誤殺（樣本數 / 基線門檻）都要鎖住：任一失效，遊戲心跳與 SSE 會
 * 在 20 秒後被整批重置。 */
static void test_stall_starved(void) {
    const time_t T = 1000000;
    const uint64_t AUDIO = 24ULL * 1024ULL;  /* 12KB/s 的音訊：每 2 秒窗口 24KB */
    const int ENOUGH = CONN_STALL_STARVED_MIN_SAMPLES;

    /* 從未轉發（握手階段）→ 不判定 */
    CHECK(conn_stall_starved(T, 0, AUDIO, ENOUGH) == 0);

    /* 樣本不足：還沒資格說「本來穩定在收」。
     * 這道門檻把 keep-alive、長輪詢、單次大檔下載擋在外面。 */
    CHECK(conn_stall_starved(T, T - 100, AUDIO, ENOUGH - 1) == 0);
    CHECK(conn_stall_starved(T, T - 100, AUDIO, 0) == 0);

    /* 基線太低：遊戲心跳（幾百 bytes）、SSE 單事件（1~2KB）不能被砍 */
    CHECK(conn_stall_starved(T, T - 100, 800, ENOUGH) == 0);
    CHECK(conn_stall_starved(T, T - 100, 1536, ENOUGH) == 0);
    /* 邊界：基線門檻用 >=（剛好 4KB 可以判定，少 1 byte 不行） */
    CHECK(conn_stall_starved(T, T - 100, CONN_STALL_STARVED_MIN_BYTES, ENOUGH) == 1);
    CHECK(conn_stall_starved(T, T - 100, CONN_STALL_STARVED_MIN_BYTES - 1, ENOUGH) == 0);

    /* 靜默門檻：20 秒。邊界用 >=（剛好 20 秒判定，19 秒不判） */
    CHECK(conn_stall_starved(T, T - (CONN_STALL_STARVED_SEC - 1), AUDIO, ENOUGH) == 0);
    CHECK(conn_stall_starved(T, T - CONN_STALL_STARVED_SEC, AUDIO, ENOUGH) == 1);

    /* 主場景：12KB/s 音訊穩定播放 12 秒後死掉，靜默 25 秒 → 判定。
     * 這是舊版完全抓不到的形狀：2 秒窗口 24KB 過不了 32KB 的絕對門檻。 */
    CHECK(conn_stall_starved(T, T - 25, AUDIO, ENOUGH) == 1);

    /* 舊版殭屍（每 50 秒擠 6KB）：基線 6KB 仍高於 4KB 門檻，靜默 50 秒 → 判定。
     * 這種連線在舊版靠「每次滴流重置閒置計時器」可以存活一小時。 */
    CHECK(conn_stall_starved(T, T - 50, 6ULL * 1024ULL, ENOUGH) == 1);

    /* 大緩衝播放器暫停：連線健康但閒置。位元組層面與死掉無法區分，
     * 20 秒後會被回收 —— 這是刻意的取捨（代價是重連一次，不是丟資料）。 */
    CHECK(conn_stall_starved(T, T - 30, 300ULL * 1024ULL, ENOUGH) == 1);

    /* 系統時鐘被往回調（now < last_progress）→ 差值為負，不得判定 */
    CHECK(conn_stall_starved(T, T + 100, AUDIO, ENOUGH) == 0);
}

/* TCP_INFO 分流：把「路徑黑洞」與「對端沒送」分開（1.8.7）。
 *
 * 為什麼值得測：這支決定的兩端都是使用者直接感受到的
 *   - 判錯成 PEER_IDLE：真黑洞的連線不會被砍，卡到 starved 的 20 秒甚至 300 秒；
 *   - 判錯成 BLACKHOLE：健康的連線被砍，客戶端要重付 TCP+TLS+slow start
 *     （RTT 240ms 的鏈路上約 0.5~1.2 秒），比不砍更慢。
 * 三態的邊界（3 秒、unacked 0/1、notsent 0/1）全部鎖住。 */
static void test_classify_stall(void) {
    conn_tcpinfo_t ti;

    /* 沒有證據：NULL 與 valid=0 都必須交回舊規則，不能表態 */
    CHECK(conn_classify_stall(NULL) == CONN_PROBE_UNKNOWN);
    memset(&ti, 0, sizeof(ti));
    ti.unacked = 5;
    ti.last_ack_ms = 99999;
    CHECK(conn_classify_stall(&ti) == CONN_PROBE_UNKNOWN);

    /* 真黑洞：有段在飛 + ACK 空窗 >= 3 秒 */
    memset(&ti, 0, sizeof(ti));
    ti.valid = 1;
    ti.unacked = 1;
    ti.last_ack_ms = CONN_BLACKHOLE_ACK_MS;
    CHECK(conn_classify_stall(&ti) == CONN_PROBE_BLACKHOLE);
    ti.unacked = 42;
    ti.last_ack_ms = 11000;   /* 實測 low-rate 事件的靜默 4~11 秒落在這裡 */
    CHECK(conn_classify_stall(&ti) == CONN_PROBE_BLACKHOLE);

    /* 邊界：ACK 空窗剛好差 1ms → 還不能斷定 */
    ti.last_ack_ms = CONN_BLACKHOLE_ACK_MS - 1;
    CHECK(conn_classify_stall(&ti) == CONN_PROBE_UNKNOWN);

    /* 有段在飛但 ACK 新鮮 → 正常傳輸中，不能砍 */
    memset(&ti, 0, sizeof(ti));
    ti.valid = 1;
    ti.unacked = 8;
    ti.last_ack_ms = 20;
    CHECK(conn_classify_stall(&ti) == CONN_PROBE_UNKNOWN);

    /* 對端沒送：沒有任何段在飛、送佇列也空 ⇒ 路徑是通的 */
    memset(&ti, 0, sizeof(ti));
    ti.valid = 1;
    ti.last_ack_ms = 60000;   /* ACK 很久以前，但當時已經全部確認完 */
    CHECK(conn_classify_stall(&ti) == CONN_PROBE_PEER_IDLE);

    /* 還有位元組沒送出（送佇列非空）→ 不是「對端沒送」，是我們自己塞住，
     * 交回舊規則（這種形狀通常是客戶端 backpressure，已由 t2c_len 排除）。 */
    memset(&ti, 0, sizeof(ti));
    ti.valid = 1;
    ti.notsent = 4096;
    CHECK(conn_classify_stall(&ti) == CONN_PROBE_UNKNOWN);

    /* 兩個方向都非零（有段在飛 + 有東西沒送）但 ACK 新鮮 → UNKNOWN */
    memset(&ti, 0, sizeof(ti));
    ti.valid = 1;
    ti.unacked = 3;
    ti.notsent = 4096;
    ti.last_ack_ms = 100;
    CHECK(conn_classify_stall(&ti) == CONN_PROBE_UNKNOWN);
}

/* 新建連線的寬限期：讓低速規則跳過 slow start 與首個回應的等待期。
 *
 * 為什麼值得測：這道保護的失效方向是「安靜的」—— 少了它不會有任何錯誤，
 * 只會讓「剛建立、搬了 40KB、伺服器要想 5 秒」的連線被 RST，客戶端重連後
 * 再等一次。反過來設得太寬（例如忘了回 0）會讓真黑洞的連線永遠不被回收，
 * 又退回 300 秒卡頓。兩端都要鎖住。 */
static void test_grace_period(void) {
    const time_t T = 1000000;
    const int G = CONN_STALL_LOWRATE_GRACE_SEC;

    /* 沒啟用寬限、或建連時刻未知 → 不保護（保持舊行為）。
     * created_at 未初始化是 0；這裡若回 1，所有連線都會永遠不被判定。 */
    CHECK(conn_in_grace_period(T, T - 1, 0) == 0);
    CHECK(conn_in_grace_period(T, T - 1, -5) == 0);
    CHECK(conn_in_grace_period(T, 0, G) == 0);

    /* 剛建立、寬限期內 → 保護 */
    CHECK(conn_in_grace_period(T, T, G) == 1);
    CHECK(conn_in_grace_period(T, T - 1, G) == 1);
    CHECK(conn_in_grace_period(T, T - 9, G) == 1);

    /* 邊界：剛好滿 10 秒 → 寬限結束（用 < 而非 <=） */
    CHECK(conn_in_grace_period(T, T - 10, G) == 0);

    /* 真黑洞不會被寬限放過：10 + 4 秒後低速規則仍會回收 */
    CHECK(conn_in_grace_period(T, T - 14, G) == 0);

    /* 系統時鐘被往回調（now < created_at）→ 保護，不因時鐘跳動誤殺 */
    CHECK(conn_in_grace_period(T, T + 100, G) == 1);
}

/* [時鐘跳變 2026-12-09] time(NULL) 是 CLOCK_REALTIME，往前跳會讓所有連線
 * 同時被算成「停滯幾千秒」而全部 RST；往回跳會讓 now - last_check 變負數、
 * 掃描永久停擺。這支函式負責辨識跳變並給出帶正負號的平移量。 */
static void test_clock_jump_delta(void) {
    long long d = 0;
    const time_t T = 1000000;
    const int TOL = CONN_CLOCK_JUMP_TOL_SEC;

    /* 沒有基準（worker 剛啟動）→ 不可能是跳變 */
    CHECK(conn_clock_jump_delta(T, 0, TOL, &d) == 0);
    CHECK(d == 0);
    /* prev 為負數同樣視為「沒有基準」（時鐘被設到 1970 之前不該誤判） */
    CHECK(conn_clock_jump_delta(T, -1, TOL, &d) == 0);
    CHECK(d == 0);

    /* 正常前進：兩次迭代間隔 1~2 秒，遠小於容忍值 */
    CHECK(conn_clock_jump_delta(T, T, TOL, &d) == 0);
    CHECK(conn_clock_jump_delta(T + 2, T, TOL, &d) == 0);
    CHECK(d == 0);

    /* 邊界：剛好等於容忍值不算跳變（用 <= 而非 <） */
    CHECK(conn_clock_jump_delta(T + TOL, T, TOL, &d) == 0);
    CHECK(conn_clock_jump_delta(T - TOL, T, TOL, &d) == 0);
    CHECK(d == 0);

    /* 往前跳：NTP 對時 / 使用者改時間。必須回報正平移量 */
    CHECK(conn_clock_jump_delta(T + TOL + 1, T, TOL, &d) == 1);
    CHECK(d == TOL + 1);
    CHECK(conn_clock_jump_delta(T + 3600, T, TOL, &d) == 1);
    CHECK(d == 3600);

    /* 往回跳：同樣有害（掃描會停擺）。平移量必須保留負號 */
    CHECK(conn_clock_jump_delta(T - TOL - 1, T, TOL, &d) == 1);
    CHECK(d == -(TOL + 1));
    CHECK(conn_clock_jump_delta(T - 3600, T, TOL, &d) == 1);
    CHECK(d == -3600);

    /* out_delta 可為 NULL：只問「有沒有跳」時不得崩潰 */
    CHECK(conn_clock_jump_delta(T + 3600, T, TOL, NULL) == 1);
    CHECK(conn_clock_jump_delta(T, T, TOL, NULL) == 0);

    /* tol_sec <= 0：任何非零差距都算跳變（不啟用容忍） */
    CHECK(conn_clock_jump_delta(T, T, 0, &d) == 0);
    CHECK(conn_clock_jump_delta(T + 1, T, 0, &d) == 1);
    CHECK(d == 1);
    CHECK(conn_clock_jump_delta(T - 1, T, 0, &d) == 1);
    CHECK(d == -1);
}

int main(void) {
    test_interest();
    test_interest_null_outputs();
    test_grace_expired();
    test_eof_reap();
    test_should_rst();
    test_stall_expired();
    test_stall_lowrate();
    test_stall_starved();
    test_classify_stall();
    test_grace_period();
    test_clock_jump_delta();
    if (g_failures == 0) {
        printf("conn_forward_test: ALL PASS\n");
        return 0;
    }
    printf("conn_forward_test: %d FAILED\n", g_failures);
    return 1;
}
