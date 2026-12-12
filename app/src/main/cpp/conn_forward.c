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

/* [武裝過期 2026-12-12] 低速規則的「剛才還很快」必須是**剛才**。
 * 只問窗口多大會讓一條曾經爆量、現在閒置的連線永久武裝 —— 見 conn_forward.h。 */
int conn_window_is_fresh(time_t now, time_t window_at, uint64_t window_bytes,
                         uint64_t min_bytes, int arm_sec) {
    /* 從未出現過達門檻的窗口：本來就是低速/閒置連線，沒有「剛才很快」可言。 */
    if (window_at == 0) return 0;

    /* 窗口本身沒過門檻。 */
    if (window_bytes < min_bytes) return 0;

    /* 系統時鐘被往回調：相對差失去意義，寧可不判定。 */
    if (now < window_at) return 0;

    /* 爆量已經超過 arm_sec：此刻是「閒置」，不是「停滯」。 */
    return (now - window_at <= (time_t)arm_sec) ? 1 : 0;
}

int conn_stall_lowrate(time_t now, time_t last_progress, time_t window_at,
                       uint64_t window_bytes, int stall_sec, uint64_t min_bytes) {
    /* 窗口太舊或太小 ⇒ 這條連線此刻是閒置，不是停滯。
     * 這種形狀交給 starved(20s) 的基線規則，它看的是「本來穩定收多少」，
     * 不會因為一次歷史爆量就永遠武裝。 */
    if (!conn_window_is_fresh(now, window_at, window_bytes, min_bytes,
                              CONN_STALL_LOWRATE_ARM_SEC)) {
        return 0;
    }

    return conn_stall_expired(now, last_progress, window_bytes, stall_sec, min_bytes);
}

int conn_stall_starved(time_t now, time_t last_progress,
                       uint64_t baseline_bytes, int samples) {
    /* 從未轉發過任何位元組：連線剛建立或握手階段，不屬於「停滯」。 */
    if (last_progress == 0) return 0;

    /* 樣本不足：還沒有資格說「這條連線本來穩定在收資料」。
     * 這道門檻同時把 keep-alive、長輪詢、單次下載擋在外面 ——
     * 它們湊不到 6 個連續的非零窗口。 */
    if (samples < CONN_STALL_STARVED_MIN_SAMPLES) return 0;

    /* 基線太低：本來就是心跳/事件流，不是「有資料需求卻被卡住」。
     * 遊戲心跳幾百 bytes、SSE 單事件 1~2KB，都落在這裡。 */
    if (baseline_bytes < CONN_STALL_STARVED_MIN_BYTES) return 0;

    /* 還沒停夠久：可能只是正常的節奏起伏（暫停、緩衝、切集）。 */
    return (now - last_progress >= CONN_STALL_STARVED_SEC) ? 1 : 0;
}

int conn_classify_stall(const conn_tcpinfo_t *ti) {
    /* 沒有證據就不表態：getsockopt 失敗（fd 已關、非 TCP）、或呼叫端標記
     * 欄位不可信時，一律交回舊規則，絕不能因為「讀不到」而放行回收。 */
    if (!ti || !ti->valid) return CONN_PROBE_UNKNOWN;

    /* 有段在飛、卻超過 3 秒沒收到任何 ACK ⇒ 上行或下行至少一個方向斷了。
     * 這是唯一能「比 low-rate 更快砍」的硬證據：low-rate 要等 4 秒靜默，
     * 這裡 3 秒就能確定，而且與「對端有沒有在送」無關。 */
    if (ti->unacked > 0 && ti->last_ack_ms >= CONN_BLACKHOLE_ACK_MS) {
        return CONN_PROBE_BLACKHOLE;
    }

    /* 沒有任何段在飛、送佇列也空了 ⇒ 這條連線的位元組都已經被對端收下，
     * 路徑是通的，只是對端還沒送下一批。此時的靜默是「對方在處理」，
     * 不是「出口死了」；砍掉只會強迫客戶端重連（≈0.5~1.2 秒）。 */
    if (ti->unacked == 0 && ti->notsent == 0) {
        return CONN_PROBE_PEER_IDLE;
    }

    /* 其餘形狀（例如 unacked > 0 但 ACK 還新鮮、有段在飛且剛好卡在 3 秒邊界）
     * 都不足以斷定，交回舊規則繼續觀察。 */
    return CONN_PROBE_UNKNOWN;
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

int conn_clock_jump_delta(time_t raw, time_t prev, int tol_sec, long long *out_delta) {
    /* 還沒有基準（worker 剛啟動、或呼叫端沒保存上一輪的 now）：
     * 沒有可比對的東西，不可能是「跳變」。 */
    if (out_delta) *out_delta = 0;
    if (prev <= 0) return 0;

    long long d = (long long)raw - (long long)prev;

    /* 兩個方向同樣有害：往前跳會把全部連線判成停滯（全殺），
     * 往回跳會讓 now - last_check 變負數（掃描永久停擺）。 */
    long long mag = (d < 0) ? -d : d;
    if (mag <= (long long)tol_sec) return 0;

    /* 平移量必須保留正負號：呼叫端要拿它把時間戳搬回同一條時間軸上。 */
    if (out_delta) *out_delta = d;
    return 1;
}

int conn_forward_should_rst(int abortive, int queued_bytes) {    /* 正常完成：資料已交給核心，讓它用 FIN 送完。
     * 這裡刻意不看 queued_bytes —— TIOCOUTQ 在蜂巢路徑上幾乎恆 > 0（只是
     * 還沒被 ACK），拿它當「該丟棄」的依據會讓正常連線全部變成 RST。 */
    if (!abortive) return 0;
    /* 異常中斷：佇列裡還有東西就丟掉，不留 orphan 在蜂巢上重傳。 */
    return queued_bytes > 0 ? 1 : 0;
}
