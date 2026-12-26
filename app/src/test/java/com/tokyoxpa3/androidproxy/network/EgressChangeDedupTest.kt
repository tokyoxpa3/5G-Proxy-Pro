package com.tokyoxpa3.androidproxy.network

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [EgressChangeDedup] 的迴歸測試。
 *
 * 現場：一次真實換 IP 被 STUN 與 ECHO 先後看到，ECHO 在 4 分 31 秒後把 49 條
 * 已經在新出口上重建的健康連線全部 shutdown。
 */
class EgressChangeDedupTest {

    private val t0 = 1_000_000L

    @Test
    fun otherSourceWithinWindowIsCatchUp() {
        // 01:06:13 STUN → 01:10:44 ECHO，相隔 271 秒
        assertTrue(
            EgressChangeDedup.isCatchUp(
                lastResetSource = PublicIPChecker.Source.STUN,
                lastResetAtMs = t0,
                currentSource = PublicIPChecker.Source.ECHO,
                nowMs = t0 + 271_000L
            )
        )
    }

    @Test
    fun sameSourceIsNeverCatchUp() {
        // 同一來源再次看到變更 = 真的又換了一次 IP
        assertFalse(
            EgressChangeDedup.isCatchUp(
                lastResetSource = PublicIPChecker.Source.STUN,
                lastResetAtMs = t0,
                currentSource = PublicIPChecker.Source.STUN,
                nowMs = t0 + 1_000L
            )
        )
    }

    @Test
    fun otherSourceOutsideWindowIsNotCatchUp() {
        assertFalse(
            EgressChangeDedup.isCatchUp(
                lastResetSource = PublicIPChecker.Source.STUN,
                lastResetAtMs = t0,
                currentSource = PublicIPChecker.Source.ECHO,
                nowMs = t0 + EgressChangeDedup.DEDUP_WINDOW_MS + 1
            )
        )
    }

    @Test
    fun noPreviousResetIsNotCatchUp() {
        assertFalse(
            EgressChangeDedup.isCatchUp(
                lastResetSource = null,
                lastResetAtMs = 0L,
                currentSource = PublicIPChecker.Source.ECHO,
                nowMs = t0
            )
        )
    }

    @Test
    fun clockRollbackIsNotCatchUp() {
        assertFalse(
            EgressChangeDedup.isCatchUp(
                lastResetSource = PublicIPChecker.Source.STUN,
                lastResetAtMs = t0,
                currentSource = PublicIPChecker.Source.ECHO,
                nowMs = t0 - 1_000L
            )
        )
    }

    @Test
    fun echoFirstThenStunIsAlsoCatchUp() {
        assertTrue(
            EgressChangeDedup.isCatchUp(
                lastResetSource = PublicIPChecker.Source.ECHO,
                lastResetAtMs = t0,
                currentSource = PublicIPChecker.Source.STUN,
                nowMs = t0 + 15_000L
            )
        )
    }
}
