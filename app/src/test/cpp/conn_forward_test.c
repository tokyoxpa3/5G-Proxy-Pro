/* conn_forward 純函式單元測試：鎖住 worker 資料轉發狀態機的兩個決策核心——
 * 事件興趣遮罩（level-triggered 熱迴圈防護）與半關閉 grace 期（CLOSE_WAIT 回收）。
 * 與 conn_state_test.c 相同，零 Android/JNI/socket/epoll 依賴，host 直接編譯執行。 */
#include "conn_forward.h"

#include <stdio.h>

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

int main(void) {
    test_interest();
    test_interest_null_outputs();
    test_grace_expired();
    test_eof_reap();
    test_should_rst();
    if (g_failures == 0) {
        printf("conn_forward_test: ALL PASS\n");
        return 0;
    }
    printf("conn_forward_test: %d FAILED\n", g_failures);
    return 1;
}
