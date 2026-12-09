#include "conn_forward.h"

void conn_forward_interest(int closed, int client_eof, int target_eof,
                           int c2t_pending, int t2c_pending,
                           uint32_t *client_ev, uint32_t *target_ev) {
    uint32_t c_ev = 0, t_ev = 0;

    if (!closed) {
        // client fd：未半關閉才 arm RDHUP/IN；半關閉後不再 arm RDHUP——否則
        // level-triggered EPOLLRDHUP 會持續就緒而反覆觸發（熱迴圈）。這與 target
        // 側對稱，先前只處理了 target 側、client 側是漏的。t2c 有待送資料才需 OUT。
        if (!client_eof) {
            c_ev |= CONN_FWD_RDHUP;
            if (!c2t_pending) c_ev |= CONN_FWD_IN;
        }
        if (t2c_pending) c_ev |= CONN_FWD_OUT;

        // target fd：未半關閉才 arm RDHUP（半關閉後持續 arm 只會讓 level-triggered
        // RDHUP 反覆觸發 = 熱迴圈）。
        //
        // ⚠️ [2026-12-04 修正] IN 不能跟著一起關掉。FIN 只代表「對端不會再送」，
        // 不代表「我們的接收緩衝區已經空了」—— 對端在 FIN 之前送出的資料還躺在
        // 緩衝區裡等我們讀。舊版一旦看到 RDHUP 就 disarm IN，於是「大 body + 慢速
        // 客戶端」會在下載途中停止讀取：事件迴圈再也不被喚醒，剩下的資料只能等
        // 2 秒 grace 被強制回收 → 客戶端拿到乾淨的 EOF 但 body 少了一截（實測
        // 512KB 只收到 320~425KB，且不會有任何錯誤訊息）。
        // IN 是 level-triggered：資料讀完後自然不再就緒，不會造成熱迴圈。
        if (!target_eof) t_ev = CONN_FWD_RDHUP;
        if (!t2c_pending) t_ev |= CONN_FWD_IN;
        if (c2t_pending) t_ev |= CONN_FWD_OUT;
    }

    if (client_ev) *client_ev = c_ev;
    if (target_ev) *target_ev = t_ev;
}

int conn_forward_grace_expired(time_t now, time_t eof_since, time_t grace) {
    if (eof_since == 0) return 0; /* 尚未 FIN */
    return (now - eof_since >= grace) ? 1 : 0;
}

int conn_forward_eof_reap(time_t now, time_t eof_since, time_t last_progress, time_t grace) {
    if (!conn_forward_grace_expired(now, eof_since, grace)) return 0;
    /* 最近 grace 秒內還有實際進展（慢速客戶端仍在收資料）→ 不能回收，否則會把
     * 「還在傳」的連線當成「卡住」砍掉，客戶端看到乾淨 EOF 卻少了尾巴。
     * 用「距離上次進展」而不是「FIN 之後有沒有進展」：前者在客戶端中途停住時
     * 仍會準時回收（CLOSE_WAIT 防護不變），後者會讓它一路撐到 300 秒 idle 逾時。 */
    if (last_progress != 0 && now - last_progress < grace) return 0;
    return 1;
}

int conn_stall_expired(time_t now, time_t last_progress,
                       uint64_t prev_window_bytes, int stall_sec,
                       uint64_t min_bytes) {
    /* 從未轉發過任何位元組：連線剛建立或握手階段，不屬於「停滯」。 */
    if (last_progress == 0) return 0;

    /* 上一個窗口沒有達到高速門檻 → 本來就是低速/閒置連線，不是出口故障。
     * 這一條是防誤殺遊戲、SSE、keep-alive 的關鍵，不可放寬。 */
    if (prev_window_bytes < min_bytes) return 0;

    /* 剛才還在高流量、現在卻完全沒有進展 → 出口已死。 */
    return (now - last_progress >= stall_sec) ? 1 : 0;
}

int conn_stall_collapsed(time_t now, time_t last_progress,
                         uint64_t window_bytes, uint64_t peak_bytes, time_t peak_time) {
    /* 從未轉發過任何位元組：不屬於「崩塌」。 */
    if (last_progress == 0) return 0;

    /* 沒有可信的峰值：這條連線從來就沒快過，我們沒有資格說它「變慢」。
     * 這一條同時也是防誤殺遊戲、心跳、長輪詢的關鍵 —— 它們的峰值本來就小。 */
    if (peak_time == 0 || peak_bytes < CONN_STALL_COLLAPSE_PEAK_BYTES) return 0;

    /* 峰值過期：太久以前的峰值不代表現在的期待。 */
    if (now - peak_time > CONN_STALL_PEAK_TTL_SEC) return 0;

    /* 還沒停夠久：可能只是正常的節奏起伏。 */
    if (now - last_progress < CONN_STALL_COLLAPSE_SEC) return 0;

    /* 現在的窗口仍在峰值的 1/8 以上 ⇒ 只是變慢，不是崩塌。 */
    return (window_bytes < peak_bytes / CONN_STALL_COLLAPSE_DIVISOR) ? 1 : 0;
}

int conn_in_grace_period(time_t now, time_t created_at, int grace_sec) {
    /* 沒啟用寬限，或建連時刻未知 ⇒ 不保護，維持舊行為。
     * created_at 沒被初始化時是 0，若這裡回 1 會讓所有連線永遠不被判定，
     * 那比誤殺更糟（卡住的串流又回到 300 秒）。 */
    if (grace_sec <= 0 || created_at == 0) return 0;

    /* 系統時鐘被往回調：now - created_at 會是負的，任何比較都失去意義。
     * 寧可少砍一條，也不要因為時鐘跳動誤殺。 */
    if (now < created_at) return 1;

    return (now - created_at < (time_t)grace_sec) ? 1 : 0;
}

int conn_forward_should_rst(int abortive, int queued_bytes) {    /* 正常完成：資料已交給核心，讓它用 FIN 送完。
     * 這裡刻意不看 queued_bytes —— TIOCOUTQ 在蜂巢路徑上幾乎恆 > 0（只是
     * 還沒被 ACK），拿它當「該丟棄」的依據會讓正常連線全部變成 RST。 */
    if (!abortive) return 0;
    /* 異常中斷：佇列裡還有東西就丟掉，不留 orphan 在蜂巢上重傳。 */
    return queued_bytes > 0 ? 1 : 0;
}
