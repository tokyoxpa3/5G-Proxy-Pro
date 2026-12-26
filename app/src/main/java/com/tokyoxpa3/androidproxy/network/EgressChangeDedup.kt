package com.tokyoxpa3.androidproxy.network

/**
 * 雙來源出口變更的去重（純函式，可用 JVM 單元測試）。
 *
 * 為什麼需要：出口探測有兩個來源 —— STUN（常態，每 15~30 秒）與 ECHO（TCP 校正，
 * 每 5 分鐘）。兩者各自保存基線是對的（UDP/TCP 可能落在不同 NAT 池），但一次真實的
 * 換 IP 會被兩者先後看到：STUN 當下就發現，ECHO 要等到下一次校正（最多 5 分鐘後）
 * 才發現。若各自都觸發清理，第二次會把「已經在新出口上重建好的健康連線」整批砍掉。
 *
 * 實測（2026-12-27 01:06:13 / 01:10:44，rodin / A15）：
 *   STUN: 49.215.148.78 → 49.215.150.64，清理 2 條
 *   ECHO: 49.215.148.78 → 49.215.150.64（同一件事），清理 49 條新連線
 *
 * 判定規則：只有「不同來源」在 [DEDUP_WINDOW_MS] 內回報的變更才算追認；
 * 同一來源再次回報變更（真的又換了一次 IP）一定要清。
 */
object EgressChangeDedup {

    /**
     * 追認窗口：ECHO 校正週期（5 分鐘）加上探測失敗退避的餘裕，取 10 分鐘。
     *
     * 不能只取 5 分鐘：換 IP 當下 echo 可能失敗數次，退避會把下一次成功校正
     * 往後推，實際追認時間可能超過一個校正週期。
     */
    const val DEDUP_WINDOW_MS = 10 * 60 * 1000L

    /**
     * 這次來源 [currentSource] 觀測到的出口變更，是否只是追認另一個來源
     * 在 [lastResetAtMs] 已經清理過的同一件事。
     *
     * @param lastResetSource 上次因出口變更而清理連線的來源；null 代表還沒清過
     * @param lastResetAtMs 上次清理的時間（epoch ms）
     * @param currentSource 這次觀測到變更的來源
     * @param nowMs 這次觀測的時間（epoch ms）
     */
    fun isCatchUp(
        lastResetSource: PublicIPChecker.Source?,
        lastResetAtMs: Long,
        currentSource: PublicIPChecker.Source,
        nowMs: Long,
        windowMs: Long = DEDUP_WINDOW_MS
    ): Boolean {
        if (lastResetSource == null) return false
        // 同一來源又看到變更 ⇒ 是真的又換了一次 IP，必須清。
        if (lastResetSource == currentSource) return false
        val elapsed = nowMs - lastResetAtMs
        // 時鐘往回跳：相對差失去意義，寧可不當成追認（寧可多清一次，不要漏判）。
        if (elapsed < 0) return false
        return elapsed <= windowMs
    }
}
