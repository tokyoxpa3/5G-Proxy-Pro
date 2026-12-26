package com.tokyoxpa3.androidproxy

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.util.Log
import android.content.SharedPreferences
import com.tokyoxpa3.androidproxy.network.EgressChangeDedup
import com.tokyoxpa3.androidproxy.network.EgressProbeBackoff
import com.tokyoxpa3.androidproxy.network.NetworkHealthClassifier
import com.tokyoxpa3.androidproxy.network.NetworkHealthStatus
import com.tokyoxpa3.androidproxy.network.PublicIPChecker
import com.tokyoxpa3.androidproxy.network.VpnDetector
import kotlinx.coroutines.*
import java.io.Closeable

class Socks5ProxyService : Service() {

    enum class ProxyStatus { STARTING, RUNNING, PAUSED, RESTARTING, STOPPED, FAILED }
    
    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    @Volatile
    private var isProxyRunning = false
    @Volatile
    private var isRestarting = false
    @Volatile
    private var proxyPaused = false
    @Volatile
    private var stopRequested = false
    // [開機自動啟動] 剩餘重試次數；使用者手動啟動 / 停止都會歸零。
    @Volatile private var autoStartRetriesLeft = 0
    @Volatile private var autoStartPort = 1080
    // [啟動競態] startProxy 的引擎啟動是非同步的；在它完成前擋下任何重建請求，
    // 否則「引擎好像掛了」的偵測會在啟動空窗期再觸發一次重建。
    @Volatile
    private var engineStarting = false
    // [協程生命週期] 每次 startProxy 的三個背景迴圈（健康檢查/watchdog/stats）綁在
    // 此 Job 上；重建或停止前先取消舊的，避免舊迴圈因 isProxyRunning 快速 false→true
    // 而漏看、與新迴圈並存累積。
    @Volatile
    private var loopsJob: Job? = null
    private var wakeLock: android.os.PowerManager.WakeLock? = null
    
    private val networkManager by lazy { 
        com.tokyoxpa3.androidproxy.network.CellularNetworkManager(this) 
    }
    // 驗證 Network 是否仍有效（避免拿已失效的 Network 去 bindSocket → EPERM）
    private val connectivityManager by lazy {
        getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
    }
    @Volatile
    private var cellularNetwork: android.net.Network? = null
    @Volatile private var lastAutoEgressResetAt = 0L
    /** 上次探測到的公網出口 IP；null 代表還沒建立基線（首次只記錄、不觸發）。 */
    @Volatile private var lastEgressIp: String? = null
    /** [lastEgressIp] 是誰說的（ECHO / STUN）。 */
    @Volatile private var lastEgressSource: PublicIPChecker.Source? = null
    /**
     * 各來源各自的上次值。
     *
     * 不能只留一個 `lastEgressIp`：echo 走 TCP、STUN 走 UDP，兩者可能落在不同 NAT 池，
     * 值本來就不同。共用一個欄位會讓「echo 失敗一次 → STUN 覆寫 → echo 恢復」把
     * 真正的 IPv4 出口變更蓋掉，變成漏判。
     */
    @Volatile private var lastEchoIp: String? = null
    @Volatile private var lastStunIp: String? = null
    /**
     * [雙來源去重 2026-12-27] 上次因「出口 IP 變更」清理連線的時間與來源。
     *
     * 一次真實換 IP 會被 STUN 與 ECHO 先後看到（ECHO 最多晚一個校正週期）。
     * 沒有這兩個欄位時，第二個來源會把同一件事再判成一次變更，把已經在新出口上
     * 重建的健康連線整批砍掉（實測 01:06:13 STUN 清 2 條 → 01:10:44 ECHO 清 49 條）。
     * 判定規則見 [EgressChangeDedup]。
     */
    @Volatile private var lastEgressResetAt = 0L
    @Volatile private var lastEgressResetSource: PublicIPChecker.Source? = null
    /** echo/STUN 都不可用時的本機 IPv6 出口。僅供顯示，不參與比對。 */
    @Volatile private var lastLocalEgressIp: String? = null
    /** 連續探測失敗次數；達到門檻代表進入「盲區」。 */
    @Volatile private var consecutiveProbeFailures = 0
    /** 進入盲區的時間點（0 代表不在盲區），用來判斷恢復時要不要保守清理。 */
    @Volatile private var egressProbeStaleSince = 0L
    /** 上次用 echo 校正 TCP 出口的時間。0 代表啟動後還沒校正過（第一次一定走 echo）。 */
    @Volatile private var lastEchoCalibrationAt = 0L
    /** 最近一次探測的摘要（位址 / 來源 / 耗時），供診斷報告顯示。 */
    @Volatile private var lastProbeSummary: String? = null
    /**
     * 最近一次 DNS 查詢實際走的路徑。
     *
     * `DnsStats` 是 native 引擎的 UDP 網域佇列計數；API 29+ 的查詢走 `DnsResolver`，
     * 完全不經過它，所以報告裡 `enq=0 ok=0 fail=0` 全部是 0。那很容易被讀成
     * 「DNS 從沒跑過」，而實際上每一次 CONNECT 都查了 —— 這一行就是用來消除誤讀。
     */
    @Volatile private var lastDnsPath: String = "unknown"
    /**
     * 上次成功的健康檢查端點。
     *
     * 下一輪先打這一個，穩態下只發 1 個請求。舊版用固定順序，於是「第一個端點被
     * 地區封鎖」的網路每一輪都要先吃滿一次 timeout —— 閒置時每 15 秒一次，一天
     * 數千次白等。這裡刻意不在換網路時清除：它只是排序提示，猜錯一次就會自己修正。
     */
    @Volatile private var lastHealthSuccessUrl: String? = null
    // 需要 ConnectivityManager 才能讀本機介面上的全域 IPv6（探測的第三層備援）
    private val publicIpChecker by lazy { PublicIPChecker(connectivityManager) }
    // [LAN 監聽重建] 最後一次送給 native 引擎的 LAN 綁定位址集合。用來判斷介面位址
    // 是否真的變了 —— 位址沒變時不重送，避免無謂地動 listener（同一位址的介面
    // 「關掉再開」由 native 每秒對帳自行修復，不需要 Java 插手）。
    @Volatile
    private var lanBindAddrs: Set<String>? = null

    /**
     * LAN 介面（Wi-Fi／熱點／USB）從什麼時候開始「全部消失」。
     *
     * 熱點（SoftAp）**不是** ConnectivityManager 的 Network —— 它沒有自己的
     * NetworkAgent，所以被關掉時不會送 `onLost`，`refreshLanBindAddrs()` 也
     * 因為「位址集合為空就刻意不動」而靜靜 return。結果：listener 仍綁在一個
     * 已經不存在的 IP 上，本機一切正常、蜂巢也在、`Status: RUNNING`，
     * 但客戶端（PC）完全連不進來 —— 使用者感受到的就是「斷網」。
     *
     * 這裡只做觀測與記錄，不動 listener（拆了會在 DHCP 空窗期誤傷）。
     */
    private var lanMissingSinceMs: Long = 0L

    /** 給環境檢查／診斷報告用。 */
    fun lanBindSummary(): String {
        val bound = lanBindAddrs?.takeIf { it.isNotEmpty() }?.joinToString(",") ?: "none"
        val live = collectLanBindAddresses().takeIf { it.isNotEmpty() }?.joinToString(",") ?: "none"
        val missing = if (lanMissingSinceMs == 0L) "no" else
            "yes(${(android.os.SystemClock.elapsedRealtime() - lanMissingSinceMs) / 1000}s)"
        return "bound=$bound live=$live missing=$missing"
    }

    /** LAN 介面是否已消失超過門檻（給 UI 判斷要不要示警）。 */
    fun lanMissingForMs(): Long =
        if (lanMissingSinceMs == 0L) 0L else android.os.SystemClock.elapsedRealtime() - lanMissingSinceMs

    private val activeSockets = java.util.concurrent.ConcurrentHashMap<Int, Any>()

    // [FdAudit 降噪] 逐連線的 created/released 日誌只在 debug 版輸出；release 版只保留
    // 異常訊號（released untracked / late winner）。以 FLAG_DEBUGGABLE 判斷，
    // 不依賴 BuildConfig，確保 F-Droid 以自身工具鏈重編時行為一致。
    private val isDebuggable by lazy {
        (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
    }

    // DNS 快取 + single-flight 的純協調邏輯抽離到 DnsCache（可單元測試）；
    // 服務層只注入實際的網路查詢。
    private val dnsCache = DnsCache()
    private val dnsExecutor = java.util.concurrent.ThreadPoolExecutor(
            4, 4,
            0L, java.util.concurrent.TimeUnit.MILLISECONDS,
            java.util.concurrent.ArrayBlockingQueue(32),
            { r -> Thread(r, "socks5-dns").apply { isDaemon = true } },
            java.util.concurrent.ThreadPoolExecutor.DiscardPolicy()
        )
    // [DNS 背壓] 並發解析上限：API 29+ 的 DnsResolver 路徑會在呼叫它的握手執行緒上
    // 以 latch.await 阻塞最多 2 秒，且不受 dnsExecutor（4 執行緒）節流。行動網路 DNS
    // 劣化時若不設限，64 個握手執行緒會全數卡在 DNS 等待，accept 進來的新連線只能排隊。
    // 超過上限的解析直接失敗（回空 → DnsCache 負快取 → REP=host unreachable），把
    // 「代理整段卡死」收斂成「超額連線快速失敗」，與 dnsExecutor 的 DiscardPolicy 精神
    // 一致。16 對個人 5G 分享的短暫並發綽綽有餘，又把劣化時卡住的執行緒壓在握手池之下。
    private val dnsConcurrency = java.util.concurrent.Semaphore(16)
    // [Happy Eyeballs] 連線競速的並行連線改用共享有界執行緒池，取代每次 CONNECT
    // 對每個解析位址 spawn 一條裸 Thread。大量並發連線下裸 Thread 會無上限產生
    // 短命執行緒（執行緒 churn）；此池上限 16 工作緒 + 128 佇列，池滿時由握手
    // 執行緒自行執行（CallerRunsPolicy），天然背壓且不丟失連線嘗試。
    private val connectExecutor = java.util.concurrent.ThreadPoolExecutor(
            8, 16,
            30L, java.util.concurrent.TimeUnit.SECONDS,
            java.util.concurrent.ArrayBlockingQueue(128),
            { r -> Thread(r, "socks5-connect").apply { isDaemon = true } },
            java.util.concurrent.ThreadPoolExecutor.CallerRunsPolicy()
        )
    // [Happy Eyeballs] RFC 8305 錯開連線的延後排程器：次要家族（IPv4）延後啟動。
    // 單執行緒 + daemon，僅在延後時間點把 IPv4 連線嘗試丟回 connectExecutor。
    private val happyEyeballsScheduler = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "socks5-happy-eyeballs").apply { isDaemon = true }
    }
    // [偵測落檔] 生命週期計數器滾動落檔：把異常信號（acquired/released/stale_skip/
    // bad_slot/purged）以緩慢節奏寫進檔案，取代揮發性 logcat——release 版也有、
    // 重開機不消失，平常不用管，出問題時翻檔案即有痕跡。
    private val engineStatsFile by lazy { java.io.File(filesDir, "engine_stats.log") }
    private val statsTimeFormat = java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US)

    private fun resolveWithCache(network: android.net.Network, host: String): List<java.net.InetAddress> {
        // [關鍵修復] IP 字面值最優先處理（NetRedirector 等 redirector 只送 IP），
        // 不查 DNS、不進快取 —— 與 v1.5 getAllByName 的字面值行為一致
        IpLiteral.parse(host)?.let { return listOf(it) }
        val key = host.lowercase()
        val startedAt = System.currentTimeMillis()
        val result = dnsCache.lookupDetailed(key, startedAt) {
            doResolve(network, host)
        }
        // [issue #8] 只有「真的發了查詢」才寫一行：這一行的存在就等於證明
        // 「這個網路上小封包（UDP DNS）還通」。快取命中（含負快取）刻意不記，
        // 否則會把 1500 行的緩衝沖掉，而快取命中本來也不代表網路現在還能用。
        // 區分「查了但失敗」與「負快取命中」很重要：兩者的處置完全相反。
        if (result.queried) {
            val elapsed = System.currentTimeMillis() - startedAt
            if (result.addresses.isEmpty()) {
                AppLog.w("Dns", "failed $host ${elapsed}ms（查詢失敗，負快取 3 秒）")
            } else {
                AppLog.i("Dns", "fresh $host -> ${result.addresses.size} addr ${elapsed}ms")
            }
        }
        return result.addresses
    }

    /** 實際 DNS 查詢（僅在快取未命中時由 single-flight 的 leader 呼叫） */
    private fun doResolve(network: android.net.Network, host: String): List<java.net.InetAddress> {
        // [DNS 背壓] 先搶並發額度：額度滿代表 DNS 正在劣化（多個 leader 各自等滿逾時），
        // 此時與其讓這個握手執行緒再卡 2 秒，不如立刻失敗 → 負快取 → REP=host unreachable。
        if (!dnsConcurrency.tryAcquire()) {
            lastDnsPath = "rejected (concurrency full)"
            return emptyList()
        }
        try {
            // [穩定性修復] DNS 查詢優先走 DnsResolver API（API 29+）：
            // 舊路徑 network.getAllByName() 是不可中斷的阻塞呼叫，行動網路 DNS 劣化時
            // 4 個 socks5-dns 執行緒會全部卡死（future.cancel 無法中斷底層解析），
            // 新查詢只能靠 DiscardPolicy 快速失敗 —— 表現即「代理突然連不上」。
            // DnsResolver 內建逾時 + CancellationSignal 可真正取消，不留卡死執行緒。
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                // 逾時/失敗 → 回空清單，交由 DnsCache 負快取 3 秒
                lastDnsPath = "DnsResolver"
                return resolveWithDnsResolver(network, host) ?: emptyList()
            }
            // 5G 網路劣化時 DNS 可能長時間無回應；加上 1 秒 timeout，
            // 避免 handshake 線程被 DNS 卡死（線程池全滿時新連線會被直接拒絕）。
            // 失敗（超時/無結果）也回空清單，交由 DnsCache 負快取 3 秒。
            lastDnsPath = "getAllByName"
            return try {
                val future = dnsExecutor.submit<List<java.net.InetAddress>> {
                    HappyEyeballs.orderIpv6First(
                        network.getAllByName(host)
                            .filterNot { it.isAnyLocalAddress || it.isLoopbackAddress || it.isLinkLocalAddress }
                    ) { it is java.net.Inet6Address }
                }
                try {
                    future.get(1, java.util.concurrent.TimeUnit.SECONDS)
                } finally {
                    future.cancel(true)
                }
            } catch (e: Exception) {
                emptyList()
            }
        } finally {
            dnsConcurrency.release()
        }
    }

    /**
     * 以 DnsResolver API 解析（API 29+）：系統內建重試/逾時，CancellationSignal
     * 可真正取消底層查詢。回傳 null 代表不支援或查詢逾時（呼叫端自行決定 fallback）。
     */
    private fun resolveWithDnsResolver(network: android.net.Network, host: String): List<java.net.InetAddress>? {
        val latch = java.util.concurrent.CountDownLatch(1)
        val answer = java.util.concurrent.atomic.AtomicReference<List<java.net.InetAddress>>()
        val signal = android.os.CancellationSignal()
        try {
            val callback = object : android.net.DnsResolver.Callback<List<java.net.InetAddress>> {
                override fun onAnswer(res: List<java.net.InetAddress>, rcode: Int) {
                    answer.set(res)
                    latch.countDown()
                }

                override fun onError(error: android.net.DnsResolver.DnsException) {
                    latch.countDown()
                }
            }
            android.net.DnsResolver.getInstance().query(
                network,
                host,
                android.net.DnsResolver.FLAG_NO_RETRY,
                java.util.concurrent.Executor { r -> r.run() }, // callback 只做原子寫入 + countDown，可直接在原執行緒執行
                signal,
                callback
            )
        } catch (e: Exception) {
            return null
        }
        // 最多等 2 秒；逾時就取消底層查詢（與 handshake 可接受延遲相符）
        val done = try {
            latch.await(2, java.util.concurrent.TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            false
        }
        if (!done) {
            signal.cancel()
            return null
        }
        val res = answer.get() ?: return emptyList()
        return HappyEyeballs.orderIpv6First(
            res.filterNot { it.isAnyLocalAddress || it.isLoopbackAddress || it.isLinkLocalAddress }
        ) { it is java.net.Inet6Address }
    }
    
    companion object {
        const val TAG = "Socks5ProxyService"
        const val NOTIFICATION_ID = 1001
        const val CHANNEL_ID = "socks5_proxy_channel"
        const val ACTION_START_PROXY = "START_PROXY"
        const val ACTION_STOP_PROXY = "STOP_PROXY"
        const val EXTRA_PORT = "PROXY_PORT"
        // [偵測落檔] 生命週期計數器滾動落檔上限（超過則砍半保留最新）
        private const val STATS_LOG_MAX_BYTES = 64L * 1024
        private const val STATS_LOG_KEEP_BYTES = 32L * 1024

        // [socket 緩衝] 出向 socket 的 SO_RCVBUF/SO_SNDBUF 目標值。
        // 實測（小米 Pad Mini / Android 15）：net.core.rmem_max = wmem_max = 8 MB，
        // 但 rmem_default = wmem_default 只有 224 KB —— UDP relay 的 worker 一次只
        // 讀一個 datagram 再寫給 client，QUIC 的突發（例如 Turnstile 載入挑戰頁時
        // 一次數十個 datagram）很容易在 kernel 佇列就被丟掉，接著就是重傳與卡頓。
        // 3 MB 與 TCP 出口一致，且遠低於 8 MB 上限（kernel 會把值加倍後套用）。
        private const val SOCKET_BUFFER_BYTES = 3 * 1024 * 1024

        // [開發者開關] 逐行 UDP session 拆除 log 的偏好設定鍵（存於 "proxy_config"）。
        // 預設 false：一般使用者不需要逐行明細，開了只會把 logcat 沖掉。拆除的
        // 「分類計數」不受此開關影響，永遠落檔 —— 所以預設也不會回到完全靜默。
        const val PREF_UDP_VERBOSE_LOG = "udp_verbose_log"

        // [開機自動啟動] 兩個鍵都存在 "proxy_config"。
        // PREF_AUTO_START：使用者開關，**預設關**（代理預設無認證，預設開等於每次開機
        // 在區域網路上自動開一個開放式 SOCKS5）。PREF_WAS_RUNNING：使用者最後的意圖 ——
        // 收到 START 設 true、收到 STOP 設 false；失敗或被系統殺掉不改它，
        // 所以「使用者按過停止」的代理開機後不會被悄悄拉起來。
        const val PREF_AUTO_START = "auto_start_on_boot"
        const val PREF_WAS_RUNNING = "was_running"
        // 由 BootReceiver 發出的啟動帶此 extra：開機初期蜂巢式 / Wi-Fi 常常還沒就緒，
        // 這種啟動失敗時改為延遲重試，而不是直接 FAILED 收掉。
        const val EXTRA_AUTO_START = "AUTO_START"
        private const val AUTO_START_RETRIES = 5
        private const val AUTO_START_RETRY_DELAY_MS = 15_000L

        /**
         * 自動清理（NetworkCallback 觸發）的最短間隔。
         * 換 IP 期間系統可能連續回報數個 Network 變動，節流可避免把剛重連的
         * 下載又切一次；由 Relay 明確送來的通知不走這條限制。
         */
        const val AUTO_RESET_THROTTLE_MS = 5_000L

        /**
         * 出口 IP 探測間隔。
         *
         * 電信端在核心網側換出口（CGNAT 重綁 / 錨點遷移）時，Network 物件與本地
         * IP 都不變，framework 完全不回呼 —— 實測同一個蜂巢 Network 建了 8 小時沒重建，
         * 公網出口 IP 卻已經換過好幾次。沒有這個探測就只能等 300 秒 idle 逾時，
         * 期間所有舊連線都是黑洞。
         */
        private const val EGRESS_PROBE_INTERVAL_MS = 15_000L

        /** 閒置（沒有活躍連線）時的探測間隔：降到 30 秒省流量與電量。 */
        private const val EGRESS_PROBE_IDLE_MS = 30_000L

        /**
         * 連續失敗幾次才視為「探測盲區」。
         *
         * 3 次約 45–90 秒：足以濾掉單次抖動（換 IP 當下 echo 幾乎必然失敗一次），
         * 又不會長到讓盲區期間的變更完全沒被記錄。
         */
        private const val EGRESS_PROBE_STALE_AFTER = 3

        /**
         * 每隔多久用 echo 校正一次真正的 TCP 出口。
         *
         * STUN 是常態探測（一個 UDP 往返、約 100 bytes），但它走 UDP，與代理實際
         * 使用的 TCP 出口不一定落在同一個 NAT 池。實測這家電信商兩者相同
         * （`49.215.88.137`），但不能假設所有電信商都這樣，所以仍定期用 echo 確認。
         */
        private const val ECHO_CALIBRATION_INTERVAL_MS = 5 * 60 * 1000L

        /**
         * 「可 bind 但沒有資料回流」時最多重建幾次。
         *
         * 這種狀態（[NetworkHealthStatus.CELLULAR_STALLED]）的問題在下游資料平面，
         * 重建 native 引擎不會改變它，卻會把每一條在途連線砍掉。給 2 次是為了保留
         * 「Network 物件其實已經換了、只是回呼沒到」這種罕見情況的自癒能力；
         * 超過就停手並回報，避免變成每 45 秒一次的無限斷線迴圈（issue #8 實測 4 次）。
         */
        private const val MAX_STALLED_RESTARTS = 2

        /** 健康檢查的固定節拍。抽成常數，讓「行程停擺」的偵測能算出預期值。 */
        private const val HEALTH_TICK_MS = 15_000L

        /**
         * 節拍誤差超過這個值，就判定行程曾被系統暫停（凍結／背景限制）。
         *
         * 門檻刻意留很寬（20 秒）：GC、滿載、CPU 搶奪都可能讓協程晚個一兩秒才被排程，
         * 那種延遲沒有意義，卻會讓每一次都變成誤報。真正要抓的是「螢幕關掉後被
         * 凍住幾分鐘」那種等級的停擺 —— 門檻寬一點不會漏掉它。
         */
        private const val FREEZE_DETECT_MS = 20_000L

        /**
         * 本輪執行期間「行程被暫停」的統計（重啟代理即歸零）。
         *
         * [為什麼要量] 「螢幕關掉就沒網路、點亮又好了」有三種完全不同的成因：
         * 行動網路被收回（服務停在 PAUSED）、熱點被系統關掉、以及**行程被凍結**
         * （廠商背景限制，App 根本沒被排程）。前兩種改設定或自癒就有救，
         * 第三種只能靠使用者把 App 加進白名單 —— 但外觀完全一樣。
         *
         * 健康檢查每 15 秒跑一次；若某次節拍實際花了 35 秒以上，代表那段時間
         * 協程完全沒被排程，也就是「App 沒在跑」。這是現場唯一能分辨三者的證據。
         */
        @Volatile
        var freezeCount: Int = 0
            private set

        /** 最近一次停擺持續多久（毫秒）。 */
        @Volatile
        var lastFreezeMs: Long = 0L
            private set

        /** 累計停擺時間（毫秒）。 */
        @Volatile
        var totalFrozenMs: Long = 0L
            private set

        /**
         * 最後一次停擺發生的時間點（`elapsedRealtime`，0 = 從未發生）。
         *
         * ⚠️ 這三個統計**刻意不在「開始代理」時歸零**（1.9.1 修正）。
         * 1.9.0 原本會歸零，結果使用者重啟一次代理就把「剛才真的被凍結 27 秒」的
         * 證據抹掉，產出的診斷報告顯示 `count=0`，於是完全排除了凍結這個方向。
         * 停擺是歷史事實，不是「本輪狀態」；要判斷有沒有改善，看「距今多久」就夠。
         */
        @Volatile
        var lastFreezeAtElapsedMs: Long = 0L
            private set

        /** 給環境檢查與診斷報告用的一行摘要。 */
        fun freezeSummary(): String {
            val ago = if (lastFreezeAtElapsedMs == 0L) "never" else {
                val d = (android.os.SystemClock.elapsedRealtime() - lastFreezeAtElapsedMs) / 1000
                if (d < 60) "${d}s" else "${d / 60}m"
            }
            return "freeze=count=$freezeCount last=${lastFreezeMs / 1000}s " +
                "total=${totalFrozenMs / 1000}s ago=$ago"
        }

        /**
         * 行動網路遺失後，隔多久重新向系統請求一次。
         *
         * [為什麼需要] `startMonitoring()` 只在啟動時呼叫一次，它發出的
         * `requestNetwork()` 是一個「持續性請求」—— 系統會在服務存活期間替本 App
         * 維持那條 PDN。但這份請求並非不可撤銷：廠商的省電機制、PDN 重建、
         * 或系統把 App 冷凍再解凍，都可能讓請求失效而**不補發 onAvailable**。
         *
         * 失效之後的形狀很誤導人：服務停在 PAUSED 等一個永遠不會來的回呼，
         * 代理看起來還開著、本機監聽也還在，但新連線全部出不去。而使用者只要
         * 「打開 App」就會恢復 —— 因為主畫面每次刷新都會再發一次 requestNetwork，
         * 把 PDN 重新掛回去。症狀於是變成「很容易沒網路，重進 App 又好了」。
         *
         * 60 秒是取捨：太短會在真的沒訊號時每分鐘空轉一次請求；太長則使用者
         * 已經察覺斷線了。60 秒內一定涵蓋「螢幕關閉後系統收回 PDN」的時間尺度。
         */
        private const val NETWORK_REACQUIRE_AFTER_MS = 60_000L

        /**
         * 一次健康檢查的總預算。
         *
         * 三個端點各自 3 秒連線 + 3 秒讀取，最壞會拖 18 秒 —— 比 15 秒的檢查週期
         * 還長，迴圈會變成幾乎連續探測。資料平面卡住時尤其明顯，所以設總上限。
         */
        private const val HEALTH_PROBE_BUDGET_MS = 8_000L

        /**
         * 單一端點的 timeout。
         *
         * 不縮短：204 端點的回應只有幾百 bytes，但在擁塞的蜂巢網路上 3 秒仍是合理
         * 容錯；真正的浪費是「每一輪都打同一個被封鎖的端點」，那用排序解決，不是砍 timeout。
         */
        private const val HEALTH_PROBE_ENDPOINT_TIMEOUT_MS = 3_000L

        @Volatile var isServiceRunning = false

        /**
         * 目前活著的服務實例，供 [RotationBridgeProvider] 這類同 App 內的窄介面取得。
         * 不用 startService 轉送 Intent，是因為清理連線需要直接碰到 activeSockets；
         * onCreate / onDestroy 一對一維護，不會跨服務重建殘留。
         */
        @Volatile var instance: Socks5ProxyService? = null
            private set

        @Volatile var currentStatus = ProxyStatus.STOPPED
        @Volatile var lastErrorMessage: String? = null
        // [診斷] native 生命週期計數器每次重建都歸零，看不出跨重建的歷史。
        // 這兩個值補上該脈絡，讓使用者複製的報告能直接看出「代理一直在重啟」。
        @Volatile var restartCount = 0
        @Volatile var lastHealthCheck: String? = null
        /**
         * 上一次健康探測的失敗摘要（端點 + 例外型別 + 耗時）。
         *
         * issue #8 的痛點：`FAILED (3/3)` 只說「失敗」，看不出是三個探測端點被地區
         * 封鎖（假陰性）還是真的收不到位元組 —— 這兩者的處置完全相反。這個字串
         * 會附在診斷報告裡，讓下一份回報不需要再猜。
         */
        @Volatile var lastHealthProbeDetail: String? = null
        @Volatile var onStatusChanged: ((ProxyStatus) -> Unit)? = null

        // 允許監聽的 LAN 介面前綴（Wi-Fi / 熱點 / USB 分享 / 乙太網路 / 藍牙 PAN）。
        // 刻意排除所有行動網路介面（rmnet/ccmni/wwan 等），避免代理暴露到 5G 網段。
        private val LAN_IFACE_PREFIXES = listOf(
            "wlan", "wl", "ap", "sap", "swlan", "softap",
            "rndis", "usb", "ncm", "eth", "bnep", "p2p", "up"
        )
    }
    
    override fun onCreate() {
        super.onCreate()
        instance = this
        
        val originalHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            val crashDetail = getString(
                R.string.crash_detail_format,
                java.util.Date(),
                thread.name,
                throwable.javaClass.simpleName,
                throwable.message,
                throwable.stackTraceToString()
            )
            
            getSharedPreferences("debug_log", MODE_PRIVATE)
                .edit()
                .putString("last_java_crash", crashDetail)
                .commit()

            originalHandler?.uncaughtException(thread, throwable)
        }

        createNotificationChannel()
        val pm = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
        wakeLock = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "5GProxy::WakeLock").apply { acquire() }
        
        // [根因修復 v2 2026-08-23] fromSocket()+detachFd() 是「dup」語意：同一個
        // socket 描述存在兩個 fd —— 原生（Socket 內部持有）與交給 C 的副本。
        // 實測只關任一邊都會讓描述存活成 CLOSE_WAIT 幽靈（留在 epoll 永久就緒，
        // level-triggered 事件風暴 = 過去 SIGSEGV 的源頭）。
        // 因此 C 端 finalize 會 close 自己的副本後呼叫本 callback，
        // 這裡負責收掉原生引用（socket.close()）並清理 map。
        NativeEngine.onSocketClosed = { fd ->
            val socket = activeSockets.remove(fd)
            if (socket == null) {
                // 異常訊號：釋放一個不在 map 的 fd（late winner / 雙關的洩漏徵兆），
                // 無論 debug/release 都保留，供現場洩漏追蹤。
                android.util.Log.w("FdAudit", "released untracked fd=$fd map=${activeSockets.size}")
            } else if (isDebuggable) {
                android.util.Log.d("FdAudit", "released fd=$fd map=${activeSockets.size}")
            }
            if (socket is Closeable) {
                try { socket.close() } catch (e: Exception) {}
            }
        }
    }
    
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 不使用 START_STICKY：系統重啟服務時若帶 null intent（無使用者意圖），
        // 直接停止，避免代理在「使用者已停止」後被悄悄重新啟動。
        if (intent?.action == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        val port = intent.getIntExtra(EXTRA_PORT, 1080)

        val prefs = getSharedPreferences("proxy_config", MODE_PRIVATE)
        if (intent.action == ACTION_STOP_PROXY) {
            autoStartRetriesLeft = 0
            prefs.edit().putBoolean(PREF_WAS_RUNNING, false).apply()
            stopProxy()
        } else {
            prefs.edit().putBoolean(PREF_WAS_RUNNING, true).apply()
            autoStartRetriesLeft =
                if (intent.getBooleanExtra(EXTRA_AUTO_START, false)) AUTO_START_RETRIES else 0
            autoStartPort = port
            stopRequested = false
            // 使用者主動啟動 = 新的一輪，重建次數與健康檢查結果歸零
            // （restartProxy 走的是內部路徑，不會經過這裡）
            restartCount = 0
            lastHealthCheck = null
            // [停擺統計] 刻意不歸零 —— 見 lastFreezeAtElapsedMs 的說明。
            // 使用者重啟代理不代表「剛才沒被凍結過」，歸零只會讓證據消失。
            startProxy(port)
        }
        return START_NOT_STICKY
    }
    
    override fun onBind(intent: Intent?): IBinder? = null
    
    private fun createNotificationChannel() {
        val channel = NotificationChannel(CHANNEL_ID, getString(R.string.notification_channel_name), NotificationManager.IMPORTANCE_LOW)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(channel)
    }
    
    private fun createNotification(title: String, text: String): Notification {
        val intent = Intent(this, DebugActivity::class.java)
        val pi = PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL_ID).setContentTitle(title).setContentText(text)
            .setSmallIcon(android.R.drawable.ic_dialog_info).setContentIntent(pi).setOngoing(true).build()
    }
    
    private fun startProxy(port: Int) {
        if (stopRequested || isProxyRunning) return
        // 上一輪的失敗訊息不得殘留，否則診斷報告會同時出現 RUNNING 與舊的 LastError
        lastErrorMessage = null
        isServiceRunning = true
        proxyPaused = false
        engineStarting = true
        updateStatus(ProxyStatus.STARTING)
        // startForeground(id, notification, type) 的三參數重載是 API 29 才加入；
        // minSdk 26 的裝置（Android 8/9）呼叫會 NoSuchMethodError 讓服務崩潰。
        val startNotif = createNotification(getString(R.string.notification_proxying), getString(R.string.notification_init_network))
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, startNotif, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(NOTIFICATION_ID, startNotif)
        }
        
        serviceScope.launch {
            try {
                // 啟動協程開始執行時可能已收到停止指令（stopProxy 的旗標先於本協程設定），
                // 立即退出，避免把 UI 已顯示「已停止」的狀態又翻回運行中
                if (stopRequested) { stopSelf(); return@launch }

                isProxyRunning = true
                // 每次啟動都重新建立出口 IP 基線：首次探測只記錄，不觸發清理。
                lastEgressIp = null
                lastEgressSource = null
                lastEchoIp = null
                lastStunIp = null
                lastEgressResetAt = 0L
                lastEgressResetSource = null
                lastLocalEgressIp = null
                consecutiveProbeFailures = 0
                egressProbeStaleSince = 0L
                lastEchoCalibrationAt = 0L
                lastProbeSummary = null
                // [重建迴圈修復] 先開始長期請求並監控：startMonitoring 用 requestNetwork
                // 把蜂巢式 PDN 在服務期間 pin 住，避免「一次性 request 拿到就放掉」造成
                // PDN 被系統收回 → onLost → 重建的自激迴圈。設定後再等目前可用的網路。
                networkManager.startMonitoring(
                    onAvailable = { newNetwork -> handleNetworkChange(port, newNetwork) },
                    onLost = { handleNetworkChange(port, null) },
                    onLinkChanged = { handleLinkChanged() }
                )
                networkManager.awaitNetwork(15000)
                if (stopRequested) { stopSelf(); return@launch }
                val network = networkManager.currentNetwork()
                if (network == null) { failStop(getString(R.string.error_cellular_unavailable)); return@launch }
                cellularNetwork = network
                AppLog.i(TAG, "start: port=$port egress=$network")

                // [VPN 判定改為實測] 舊版只要「系統裡存在任何 VPN 網路」就拒絕啟動。
                // 但 VPN 存在 ≠ 它接管了本 App 的路由：per-app VPN（split tunneling）
                // 未包含本 App 時，蜂巢式出口綁定完全可用，拿「存在」當前提會誤殺可用的設定。
                // 改成直接做那個真正會失敗的動作 —— bindSocket —— 失敗才拒絕；
                // 「有沒有 VPN」只用來決定把原因歸給誰（純措辭，不影響是否啟動）。
                if (!canBindCellularEgress(network)) {
                    failStop(
                        if (VpnDetector.isVpnActive(connectivityManager)) {
                            getString(R.string.error_vpn_running)
                        } else {
                            getString(R.string.error_cellular_bind_denied)
                        }
                    )
                    return@launch
                }
                
                NativeEngine.socketProvider = { host, p, isUdp -> 
                    createSocketBoundToNetwork(host, p, isUdp) 
                }
                // [UDP 網域 frame] UDP relay 收到 ATYP=0x03（5G-Proxy-Client 開 Remote DNS
                // 時送的就是這種）需要「以蜂巢式網路」解析。直接重用 CONNECT 路徑同一套
                // resolveWithCache：IP 字面值快路徑、共用快取、DnsResolver 逾時、併發背壓。
                // 不走系統 getaddrinfo —— 那會用預設網路，在 Pro 手機上可能繞回 VPN。
                // 快取命中是常態（同一網域多半已由 TCP CONNECT 解析過）；回 null 則該 frame 丟棄。
                NativeEngine.hostResolver = { host ->
                    val net = cellularNetwork
                    if (net == null) null else resolveWithCache(net, host).firstOrNull()?.hostAddress
                }
                NativeEngine.registerInstance()

                val prefs = getSharedPreferences("proxy_config", android.content.Context.MODE_PRIVATE)
                val authUser = prefs.getString("auth_user", "") ?: ""
                val authPass = prefs.getString("auth_pass", "") ?: ""
                NativeEngine.setSocks5Auth(authUser, authPass)
                // [開發者開關] 每次啟動都重新套用一次：native 端的旗標是 process 全域，
                // 但服務可能被系統回收後重建，不能假設它還留著。
                NativeEngine.safeSetUdpVerboseLog(prefs.getBoolean(PREF_UDP_VERBOSE_LOG, false))
                
                // 只綁定 LAN 介面（Wi-Fi/熱點/USB 分享），絕不綁到行動網路
                val bindAddrs = collectLanBindAddresses()
                if (bindAddrs.isEmpty()) {
                    failStop(getString(R.string.error_no_lan_interface))
                    return@launch
                }
                Log.i(TAG, "SOCKS5 listener bind addresses: ${bindAddrs.joinToString()}")
                AppLog.i(TAG, "listener bind: ${bindAddrs.joinToString()}")
                lanBindAddrs = bindAddrs.toSet()
                val startResult = NativeEngine.startSocks5Server(port, bindAddrs)
                if (startResult != "Started") {
                    failStop(getString(R.string.error_native_start, startResult))
                    return@launch
                }
                if (stopRequested) { try { NativeEngine.stopSocks5Server() } catch (e: Exception) {}; stopSelf(); return@launch }

                // [協程生命週期] 三個背景迴圈綁在同一個 Job；每次啟動先取消舊的。
                // 否則 restart 時舊迴圈只檢查 isProxyRunning，而它在 restartProxy 設
                // false 後幾乎立刻被 startProxy 設回 true，舊迴圈看不到 false 就永遠
                // 活著——每重建一次累積一組 watchdog / stats 迴圈。
                loopsJob?.cancel()
                loopsJob = serviceScope.launch {
                    launch {
                        var consecutiveFailures = 0
                        // [issue #8] 「bind 成功但沒有資料回流」的獨立計數：這種情況
                        // 重建引擎修不了，只會砍掉在途連線，所以要設上限、之後停手。
                        var stalledRestarts = 0
                        var stallNotified = false
                        // [回報用] 只在狀態「變化」時寫一行：健康檢查每 15 秒跑一次，
                        // 每次都寫會把 1500 行的緩衝沖掉，反而看不到真正的事件。
                        var lastHealthState: NetworkHealthStatus? = null
                        var lastRxBytes = NativeEngine.safeGetTrafficBytes()?.getOrNull(1) ?: 0L
                        // 行動網路從什麼時候開始消失（0 = 目前正常）。用來判斷
                        // 「等了太久、該重新向系統要一次」——見 NETWORK_REACQUIRE_AFTER_MS。
                        var networkLostSinceMs = 0L
                        while (isProxyRunning) {
                            // [停擺偵測] 協程被凍結時，delay() 不會縮短也不會報錯 ——
                            // 解凍後它只是「晚了很多才被排程」。但 elapsedRealtime 是
                            // 核心時鐘，凍結期間照樣前進，所以兩者相減就是「這段時間
                            // App 根本沒在跑」的精確秒數。詳見 [freezeCount]。
                            val tickStartMs = android.os.SystemClock.elapsedRealtime()
                            delay(HEALTH_TICK_MS)
                            if (!isProxyRunning) break
                            val tickElapsedMs = android.os.SystemClock.elapsedRealtime() - tickStartMs
                            if (tickElapsedMs >= HEALTH_TICK_MS + FREEZE_DETECT_MS) {
                                val frozenMs = tickElapsedMs - HEALTH_TICK_MS
                                freezeCount++
                                lastFreezeMs = frozenMs
                                totalFrozenMs += frozenMs
                                lastFreezeAtElapsedMs = android.os.SystemClock.elapsedRealtime()
                                AppLog.w(
                                    TAG,
                                    "行程停擺 ${frozenMs / 1000}s（系統凍結／背景限制，不是網路問題）"
                                )
                            }
                            // [熱點消失偵測] 熱點是 SoftAp，不屬於 ConnectivityManager 的
                            // Network，關閉時不會送 onLost。只觀測、不動 listener（見 lanMissingSinceMs）。
                            val boundNow = lanBindAddrs
                            if (boundNow != null && boundNow.isNotEmpty()) {
                                val liveNow = collectLanBindAddresses().toSet()
                                val allGone = liveNow.isEmpty() || boundNow.none { it in liveNow }
                                if (allGone) {
                                    if (lanMissingSinceMs == 0L) {
                                        lanMissingSinceMs = android.os.SystemClock.elapsedRealtime()
                                        AppLog.w(
                                            TAG,
                                            "LAN 介面全部消失（熱點／Wi-Fi 被系統關閉？）：" +
                                                "綁定=${boundNow.joinToString()}，客戶端將無法連線"
                                        )
                                    }
                                } else if (lanMissingSinceMs != 0L) {
                                    val goneMs = android.os.SystemClock.elapsedRealtime() - lanMissingSinceMs
                                    lanMissingSinceMs = 0L
                                    AppLog.i(TAG, "LAN 介面恢復（消失 ${goneMs / 1000}s）：${liveNow.joinToString()}")
                                }
                            }
                            // [滿載誤判] 只要 target 端仍有位元組在進來，線路顯然是通的。
                            // 滿載時 generate_204 探測容易逾時；若照舊連續 3 次失敗就重建，
                            // 會把正在下載的連線整批切斷。改以實際流量為主要健康依據。
                            val rxBytes = NativeEngine.safeGetTrafficBytes()?.getOrNull(1) ?: lastRxBytes
                            val trafficFlowing = rxBytes > lastRxBytes
                            lastRxBytes = rxBytes
                            if (trafficFlowing) {
                                consecutiveFailures = 0
                                // 真的有位元組在進來 → 資料平面沒問題，卡住的計數歸零，
                                // 下次真的卡住時才有重建額度可用。
                                stalledRestarts = 0
                                stallNotified = false
                                lastHealthCheck = "OK (traffic)"
                                continue
                            }
                            val currentNetwork = cellularNetwork
                            if (currentNetwork == null) {
                                // [自癒] 等太久就重新請求一次。
                                //
                                // 正常情況下 onLost 之後系統會自己把 PDN 補回來並送
                                // onAvailable，這裡只是乾等。但那份持續性請求有可能被
                                // 撤銷而不補發回呼（廠商省電、PDN 重建、App 冷凍解凍），
                                // 此時服務會永遠停在 PAUSED —— 使用者看到的就是「沒網路，
                                // 開一下 App 又好了」，因為主畫面刷新時會再發一次請求。
                                //
                                // 重發走 startMonitoring()：它內部先 stopMonitoring()
                                // 再 requestNetwork()，是幂等的，不會累積 callback。
                                val nowMs = android.os.SystemClock.elapsedRealtime()
                                if (networkLostSinceMs == 0L) networkLostSinceMs = nowMs
                                val lostForMs = nowMs - networkLostSinceMs
                                if (lostForMs >= NETWORK_REACQUIRE_AFTER_MS) {
                                    // 重新計時：避免每輪（15 秒）都重發一次。
                                    networkLostSinceMs = nowMs
                                    AppLog.w(
                                        TAG,
                                        "行動網路已遺失 ${lostForMs / 1000}s 仍未恢復，重新向系統請求一次"
                                    )
                                    networkManager.startMonitoring(
                                        onAvailable = { newNetwork -> handleNetworkChange(port, newNetwork) },
                                        onLost = { handleNetworkChange(port, null) },
                                        onLinkChanged = { handleLinkChanged() }
                                    )
                                }
                                lastHealthCheck = "WAITING_NETWORK"
                                continue
                            }
                            // 拿到網路就清掉計時，下次真的斷線才重新起算。
                            networkLostSinceMs = 0L
                            when (checkNetworkHealth(currentNetwork).also { health ->
                                if (health != lastHealthState) {
                                    AppLog.w(
                                        TAG,
                                        "health: ${lastHealthState?.name ?: "-"} -> ${health.name} " +
                                            "egress=$currentNetwork probe=${lastHealthProbeDetail ?: "-"}"
                                    )
                                    lastHealthState = health
                                }
                            }) {
                                NetworkHealthStatus.OK -> {
                                    consecutiveFailures = 0
                                    stalledRestarts = 0
                                    stallNotified = false
                                    lastHealthCheck = "OK"
                                }
                                NetworkHealthStatus.BLOCKED_BY_VPN -> {
                                    // 被 VPN 阻擋（設定問題：本 App 被納入 VPN 隧道）：切勿觸發 restartProxy！
                                    // 重啟無法解決設定問題，且會陷入無限重啟迴圈並切斷所有既有連線。
                                    // 註：能走到這一支，代表 bind 探測失敗且蜂巢式仍被系統驗證可用
                                    // （VALIDATED）—— 這是 NetworkHealthClassifier 判定「真的被擋」
                                    // 的完整條件；缺任何一項都會落到 NETWORK_DEAD 走重建。
                                    consecutiveFailures = 0
                                    lastHealthCheck = "BLOCKED_BY_VPN"
                                    AppLog.w(TAG, "健康檢查判定為被 VPN 阻擋（蜂巢式出口 bind 被拒且網路仍有效）；跳過自動重啟，請將本 App 排除在 VPN 之外")
                                    val nm = getSystemService(NotificationManager::class.java)
                                    nm.notify(NOTIFICATION_ID, createNotification(getString(R.string.status_proxy_running), getString(R.string.notification_vpn_warning)))
                                }
                                NetworkHealthStatus.CELLULAR_STALLED -> {
                                    // [issue #8] bind 成功、但連 HTTP 探測都收不到位元組。
                                    // 問題在下游資料平面，重建 native 引擎不會改變它，卻會把
                                    // 每一條在途連線砍掉 —— 所以只給有限次數，之後停手。
                                    consecutiveFailures++
                                    lastHealthCheck =
                                        "STALLED (${consecutiveFailures}/3, no payload)"
                                    AppLog.w(
                                        TAG,
                                        "蜂巢可 bind 但沒有資料回流 (${consecutiveFailures}/3)，" +
                                            "已重建 $stalledRestarts/$MAX_STALLED_RESTARTS 次"
                                    )
                                    if (consecutiveFailures >= 3) {
                                        consecutiveFailures = 0
                                        if (stalledRestarts < MAX_STALLED_RESTARTS) {
                                            stalledRestarts++
                                            AppLog.w(
                                                TAG,
                                                "資料平面卡住，第 $stalledRestarts/$MAX_STALLED_RESTARTS 次重建代理"
                                            )
                                            restartProxy(port)
                                            break
                                        } else if (!stallNotified) {
                                            // 重建額度用完：再重建只會製造斷線。明確告訴使用者
                                            // 問題在行動數據本身，而不是讓它靜靜地重啟。
                                            stallNotified = true
                                            lastHealthCheck =
                                                "STALLED (no payload, $MAX_STALLED_RESTARTS rebuilds exhausted)"
                                            AppLog.e(
                                                TAG,
                                                "已重建 $MAX_STALLED_RESTARTS 次仍無資料回流；停止自動重建。" +
                                                    "此症狀代表行動網路可 bind、可握手，但收不到應用層資料"
                                            )
                                            val nm = getSystemService(NotificationManager::class.java)
                                            nm.notify(
                                                NOTIFICATION_ID,
                                                createNotification(
                                                    getString(R.string.status_proxy_running),
                                                    getString(R.string.notification_cellular_stalled)
                                                )
                                            )
                                        }
                                    }
                                }
                                NetworkHealthStatus.NETWORK_DEAD -> {
                                    consecutiveFailures++
                                    lastHealthCheck = "FAILED (${consecutiveFailures}/3)"
                                    AppLog.w(TAG, "5G 網路健康檢查失敗 (${consecutiveFailures}/3)，準備自動重建...")
                                    if (consecutiveFailures >= 3) {
                                        AppLog.w(TAG, "5G 網路連續異常，自動重建代理連線...")
                                        restartProxy(port)
                                        break
                                    }
                                }
                            }
                        }
                    }

                    launch {
                        while (isProxyRunning && !stopRequested) {
                            delay(10000)
                            if (stopRequested || !isProxyRunning) break
                            if (NativeEngine.isLibraryLoaded() && !isNativeThreadAlive() && !isRestarting && !engineStarting) {
                                AppLog.e(TAG, "偵測到 Native 引擎異常停止，嘗試重啟...")
                                restartProxy(port)
                                break
                            }
                        }
                    }

                    // [LAN 監聽重建] Wi-Fi／熱點／USB 分享的介面位址可能在服務運行中變動。
                    //
                    // 舊版 listener 只在啟動時綁一次、之後永不重建，而實測（小米 Pad Mini /
                    // Android 15）：Wi-Fi 關閉時核心會直接把綁在 wlan0 位址上的 listener
                    // 關掉（/proc/net/tcp 只剩 loopback），Wi-Fi 開回來後即使 IPv4 完全沒變
                    // 也依然是空的 —— 代理顯示「運行中」卻連不上，只能手動重啟服務。
                    // 行動網路關/開之所以沒事，是因為那條路徑本來就有 onLost/onAvailable
                    // 處理，LAN 介面則從來沒有人管。
                    //
                    // native 端現在每秒把實際監聽集合對齊 desired 集合，所以「同一位址的
                    // 介面回來」會自行修復；這裡只負責在「位址本身變了」時把新集合送進去。
                    // 刻意用輪詢而非 ConnectivityManager 的 NetworkCallback：熱點分享與
                    // USB 分享介面不是 ConnectivityManager 意義下的 Network，拿不到回呼，
                    // 輪詢才能一體涵蓋三種分享方式。
                    launch {
                        while (isProxyRunning && !stopRequested) {
                            delay(5000)
                            if (stopRequested || !isProxyRunning) break
                            refreshLanBindAddrs("watchdog")
                        }
                    }

                    // [出口變更偵測] 見 EGRESS_PROBE_INTERVAL_MS 的說明。這是唯一能
                    // 覆蓋「CGNAT 只換公網出口」的手段：onAvailable 與
                    // onLinkPropertiesChanged 在這種情況下都不會觸發。
                    launch {
                        var lastProbeAt = 0L
                        while (isProxyRunning && !stopRequested) {
                            delay(5_000)
                            if (stopRequested || !isProxyRunning) break
                            val now = System.currentTimeMillis()
                            // 有活躍連線時 15 秒一次（切換後要盡快恢復）；閒置時降到
                            // 30 秒。即使閒置也要探，否則 UI 的 IP 會一直停在舊值。
                            // 連續失敗時再往後退避（見 probeInterval）。
                            val base =
                                if (activeSockets.isEmpty()) EGRESS_PROBE_IDLE_MS else EGRESS_PROBE_INTERVAL_MS
                            val interval = probeInterval(base, consecutiveProbeFailures)
                            if (now - lastProbeAt < interval) continue
                            // 先記時間再探測：探測失敗也等一個間隔，不要每 5 秒重打。
                            lastProbeAt = now
                            val net = cellularNetwork ?: continue
                            // 常態走 STUN（便宜），每 5 分鐘用 echo 校正一次 TCP 出口
                            val forceEcho =
                                now - lastEchoCalibrationAt >= ECHO_CALIBRATION_INTERVAL_MS
                            val result = publicIpChecker.probe(net, forceEcho)
                            if (result.source == PublicIPChecker.Source.ECHO) {
                                lastEchoCalibrationAt = now
                            }
                            handleEgressProbe(result)
                        }
                    }

                    // [偵測落檔] 每 5 分鐘把生命週期計數器 snapshot 落檔（release 版也有）
                    launch {
                        while (isProxyRunning && !stopRequested) {
                            delay(5 * 60 * 1000L)
                            if (stopRequested || !isProxyRunning) break
                            appendEngineStatsToFile()
                        }
                    }
                }

                updateStatus(ProxyStatus.RUNNING)
                val nm = getSystemService(NotificationManager::class.java)
                nm.notify(NOTIFICATION_ID, createNotification(getString(R.string.status_proxy_running), getString(R.string.notification_locked_format, port)))
            } catch (e: Exception) { failStop(e.message) } finally { engineStarting = false }
        }
    }

    private fun updateStatus(status: ProxyStatus) {
        currentStatus = status
        try { onStatusChanged?.invoke(status) } catch (e: Exception) {}
    }

    private fun failStop(message: String?) {
        Log.e(TAG, "代理啟動失敗: ${message ?: "unknown"}")
        lastErrorMessage = message
        isProxyRunning = false
        proxyPaused = false
        loopsJob?.cancel(); loopsJob = null
        isServiceRunning = false
        updateStatus(ProxyStatus.FAILED)
        stopNativeEngineSafely()
        try { networkManager.releaseCellularNetwork() } catch (e: Exception) {}
        cellularNetwork = null
        lanBindAddrs = null
        if (autoStartRetriesLeft > 0 && !stopRequested) {
            // 開機自動啟動：保留前景服務與 wakelock，稍後重來（網路多半只是還沒起來）
            autoStartRetriesLeft--
            Log.w(TAG, "開機自動啟動失敗，${AUTO_START_RETRY_DELAY_MS / 1000}s 後重試（剩 $autoStartRetriesLeft 次）")
            serviceScope.launch {
                delay(AUTO_START_RETRY_DELAY_MS)
                if (!stopRequested) startProxy(autoStartPort)
            }
            return
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /**
     * 收集可安全綁定的 LAN 位址：僅限 Wi-Fi / 熱點 / USB 分享等本機區域網路介面，
     * 排除 loopback、link-local 與任何行動網路介面，防止代理暴露在 5G 網段。
     */
    private fun collectLanBindAddresses(): Array<String> {
        val result = linkedSetOf<String>()
        try {
            val interfaces = java.net.NetworkInterface.getNetworkInterfaces() ?: return emptyArray()
            for (nif in interfaces) {
                if (!nif.isUp || nif.isLoopback) continue
                val name = nif.name.lowercase()
                if (!LAN_IFACE_PREFIXES.any { name.startsWith(it) }) continue
                for (addr in nif.inetAddresses) {
                    if (addr.isLoopbackAddress || addr.isLinkLocalAddress || addr.isAnyLocalAddress) continue
                    var ip = addr.hostAddress ?: continue
                    val zone = ip.indexOf('%')
                    if (zone >= 0) ip = ip.substring(0, zone)
                    result.add(ip)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "收集 LAN 綁定位址失敗", e)
        }
        return result.toTypedArray()
    }

    /**
     * [LAN 監聽重建] 重新收集 LAN 綁定位址；只有「集合真的變了」才送給 native 引擎。
     *
     * 位址集合為空時刻意不動：介面剛斷、或 Wi-Fi 剛連上但 DHCP 還沒配好位址時都可能
     * 收不到任何位址，此時清空 desired 集合只會把還活著的 listener 一起拆掉。保留舊
     * 集合即可 —— 位址不存在時 native 的每秒對帳綁不上，位址一回來就自動綁上。
     *
     * 全程不重建代理：listener 由 native 端就地增減，既有連線不受影響。
     */
    private fun refreshLanBindAddrs(reason: String) {
        if (!isProxyRunning || engineStarting || isRestarting) return
        val addrs = collectLanBindAddresses()
        if (addrs.isEmpty()) return
        val current = addrs.toSet()
        if (current == lanBindAddrs) return
        Log.w(TAG, "LAN 綁定位址變更（$reason）：${lanBindAddrs ?: emptySet()} → $current，就地更新監聽")
        lanBindAddrs = current
        NativeEngine.safeUpdateBindAddrs(addrs)
    }

    /**
     * 電信端行動網路變更（換 5G IP、PDN 重建、暫時失效…）。
     *
     * 只切換「新連線」要綁定的 Network，**不重建代理**：listener 綁的是 Wi-Fi/熱點等
     * LAN 位址，與蜂巢式無關；既有 target socket 綁在舊網路上，會由 worker 自然偵測
     * 錯誤並回收，新連線改用新 Network 即可。舊設計每個 onLost/onAvailable 都整台拆掉
     * 重建（join 192 條握手執行緒 + 關閉所有連線），在電信端換 IP 或高負載 PDN 重建時
     * 形成重建迴圈，把正在下載的連線（實測 163 條）整批切斷。
     */
    private fun handleNetworkChange(port: Int, network: android.net.Network?) {
        if (!isProxyRunning) return
        if (network != null) {
            if (network == cellularNetwork) return
            Log.w(TAG, "行動網路已更新，切換新連線使用的網路（不重建代理）")
            cellularNetwork = network
            // ★ 換 IP / PDN 重建時，「既有連線讓 worker 自然回收」這句話不成立：
            //   舊 PDP context 消失後 TCP 不會立刻 EOF，綁在舊出口的 socket 會持續
            //   重傳、cwnd 縮到最小，下載看起來就是「沒斷線但極慢」。這裡主動把它們
            //   推一把，讓客戶端改用新 Network 重連；只切連線、不重建引擎，所以不會
            //   回到當初 requestNetwork / onLost 的自激重建迴圈。
            val now = System.currentTimeMillis()
            if (now - lastAutoEgressResetAt >= AUTO_RESET_THROTTLE_MS) {
                lastAutoEgressResetAt = now
                resetStaleConnections("network_changed")
            }
            if (currentStatus == ProxyStatus.PAUSED) {
                serviceScope.launch {
                    updateStatus(ProxyStatus.RUNNING)
                    val nm = getSystemService(NotificationManager::class.java)
                    nm.notify(NOTIFICATION_ID, createNotification(getString(R.string.status_proxy_running), getString(R.string.notification_locked_format, port)))
                }
            }
        } else {
            if (cellularNetwork == null) return
            Log.w(TAG, "行動網路暫時失效，等待恢復（不重建代理）")
            cellularNetwork = null
            // 刻意**不在這裡清理連線**。此刻沒有可用出口，切掉連線後客戶端會立刻
            // 重連、但每一條都連不上（cellularNetwork == null），反而更容易觸發
            // 遊戲／通話的「連線中斷」判定。正確時機是等 onAvailable 拿到新出口
            // 再清 —— 那時客戶端重連一次就成功。
            serviceScope.launch {
                updateStatus(ProxyStatus.PAUSED)
                val nm = getSystemService(NotificationManager::class.java)
                nm.notify(NOTIFICATION_ID, createNotification(getString(R.string.notification_waiting_network), getString(R.string.notification_waiting_network)))
            }
        }
    }

    /**
     * 同一個 Network 物件、只換了本地 IP（電信端重新 attach / PDN 位址變更）。
     *
     * 這條路徑不會觸發 onAvailable，所以 [handleNetworkChange] 收不到；但舊 TCP
     * 連線的四元組已經失效，必須在這裡清掉，否則要等 300 秒 idle 才回收。
     *
     * 只清連線、不動代理：listener 綁的是 Wi-Fi/熱點位址，與蜂巢式無關；
     * 重建引擎會把 192 條握手執行緒一起 join 掉，回到當初的重建迴圈。
     */
    private fun handleLinkChanged() {
        if (!isProxyRunning) return
        val now = System.currentTimeMillis()
        // 與 handleNetworkChange 共用同一組節流：位址變更常與 onAvailable 連續
        // 抵達，兩者各清一次等於把剛重連的連線又切一次。
        if (now - lastAutoEgressResetAt < AUTO_RESET_THROTTLE_MS) return
        lastAutoEgressResetAt = now
        resetStaleConnections("link_changed")
    }

    /**
     * 目前探測到的公網出口 IP，供 UI 即時顯示。
     * 直接回傳探測結果（不另外發請求），UI 輪詢這個值就不會顯示到舊 IP。
     */
    fun currentEgressIp(): String? = lastEgressIp

    /**
     * echo 與 STUN 都不可用時，本機介面上的全域 IPv6。
     *
     * 這不是公網 echo 值（來源不同，見 [PublicIPChecker.Source]），所以只用來讓 UI
     * 在「Cellular IP: Failed」時還能顯示一點有意義的資訊 —— 至少能看出網路是活的、
     * 出口位址是什麼。
     */
    fun currentLocalEgressIp(): String? = lastLocalEgressIp

    /** 最近一次出口探測的摘要：`位址 [來源] 耗時`，供診斷報告使用。 */
    fun currentProbeSummary(): String? = lastProbeSummary

    /** 最近一次 DNS 查詢走的路徑，供診斷報告使用（見 [lastDnsPath]）。 */
    fun currentDnsPath(): String = lastDnsPath

    /**
     * 依連續失敗次數把探測間隔指數拉長（策略見 [EgressProbeBackoff]）。
     *
     * 成功一次就由 [handleEgressProbe] 把 `consecutiveProbeFailures` 歸零，
     * 間隔立刻回到正常節奏 —— 恢復不需要任何額外的「解除退避」路徑。
     */
    private fun probeInterval(baseMs: Long, consecutiveFailures: Int): Long =
        EgressProbeBackoff.interval(baseMs, consecutiveFailures)

    /**
     * 出口探測結果的狀態機。
     *
     * 三件事必須分開處理，混在一起就會互相污染：
     *
     *  - **探測失敗 ≠ 出口變更**：失敗只累計，絕不清連線。把「問不到」當成「換了」
     *    會在使用者網路不穩時反覆砍掉正在跑的下載。
     *  - **來源不同 ≠ 同一個量**：STUN 的 UDP 映射與 echo 的 TCP 出口可能落在不同
     *    NAT 池，所以兩者各自保存上次值、各自比對（見 [lastEchoIp] / [lastStunIp]）。
     *    共用一個欄位會讓其中一方把另一方的變更蓋掉。
     *  - **盲區恢復**：連續失敗達到門檻後，若恢復時仍沒有基線（啟動後從未成功），
     *    就無法證明出口沒變 → 保守清理一次，避免連線卡在黑洞裡等 300 秒逾時。
     *  - **同一件事只清一次**：STUN 與 ECHO 會先後看到同一次換 IP，第二個來源
     *    只追認、不再清理（見 [EgressChangeDedup]）。
     */
    private fun handleEgressProbe(result: PublicIPChecker.Result) {
        // 只留摘要、不逐次寫 log：探測每 15~30 秒一次，寫進環形緩衝會把其他訊息沖掉。
        // 診斷報告會讀這個值，能直接看出目前走哪一層、花多久。
        lastProbeSummary = "${result.ip ?: "fail"} [${result.source}] ${result.elapsedMs}ms"

        val ip = result.ip
        if (ip == null) {
            consecutiveProbeFailures++
            if (consecutiveProbeFailures == EGRESS_PROBE_STALE_AFTER) {
                egressProbeStaleSince = System.currentTimeMillis()
                AppLog.w(
                    TAG,
                    "出口探測連續失敗 $consecutiveProbeFailures 次，進入盲區：${result.detail}"
                )
            }
            return
        }

        val recoveredFromStale = egressProbeStaleSince != 0L

        // 本機 IPv6 只在 echo/STUN 全掛時出現。它代表「介面出口」，與公網 echo 值
        // 不是同一個量，寫進 lastEgressIp 會製造假變更 → 只記下來給 UI 用。
        if (result.source == PublicIPChecker.Source.LOCAL_IPV6) {
            if (lastLocalEgressIp != ip) {
                AppLog.i(TAG, "本機 IPv6 出口: $ip（echo/STUN 不可用，僅供顯示）")
                lastLocalEgressIp = ip
            }
            // 刻意不清 consecutiveProbeFailures / egressProbeStaleSince：
            // 這不算探測成功，盲區還沒結束。
            return
        }

        val staleForSeconds =
            if (recoveredFromStale) (System.currentTimeMillis() - egressProbeStaleSince) / 1000 else 0
        consecutiveProbeFailures = 0
        egressProbeStaleSince = 0L

        val previous = when (result.source) {
            PublicIPChecker.Source.ECHO -> lastEchoIp
            PublicIPChecker.Source.STUN -> lastStunIp
            else -> null
        }
        when (result.source) {
            PublicIPChecker.Source.ECHO -> lastEchoIp = ip
            PublicIPChecker.Source.STUN -> lastStunIp = ip
            else -> Unit
        }
        lastEgressIp = ip
        lastEgressSource = result.source

        when {
            previous == null && recoveredFromStale -> {
                // 啟動後從未建立基線，又經歷過一段盲區：那段時間的出口變更
                // 我們完全沒看到，只能保守清一次讓連線重建。
                AppLog.w(
                    TAG,
                    "出口探測從盲區恢復（盲區 ${staleForSeconds}s，現值 $ip [${result.source}]），" +
                        "期間無基線可比對 → 保守清理連線"
                )
                resetStaleConnections("egress_probe_recovered")
            }
            previous == null -> {
                // 基線只記錄不觸發：啟動當下不該清掉任何連線。
                AppLog.i(
                    TAG,
                    "出口 IP 基線: $ip [${result.source}] ${result.elapsedMs}ms" +
                        "（之後每 ${EGRESS_PROBE_INTERVAL_MS / 1000}s 比對）"
                )
            }
            previous != ip -> {
                // [雙來源去重 2026-12-27] 見 [EgressChangeDedup]：另一個來源剛清過
                // 同一次換 IP 時，這次只是追認，只更新基線、不再砍連線。
                val src = result.source ?: return
                val now = System.currentTimeMillis()
                if (EgressChangeDedup.isCatchUp(
                        lastEgressResetSource, lastEgressResetAt, src, now
                    )
                ) {
                    AppLog.i(
                        TAG,
                        "出口 IP 變更（$previous → $ip [$src]）是 " +
                            "${lastEgressResetSource} 在 ${(now - lastEgressResetAt) / 1000}s 前" +
                            "已處理過的同一件事，只更新基線不重複清理"
                    )
                } else {
                    AppLog.w(
                        TAG,
                        "出口 IP 已變更（$previous → $ip [$src]），清理綁在舊出口的連線"
                    )
                    resetStaleConnections("egress_ip_changed")
                    lastEgressResetAt = now
                    lastEgressResetSource = src
                }
            }
        }
    }

    /**
     * 切斷所有進行中的 TCP 出口連線，讓客戶端改用新的行動網路出口重連。
     *
     * ## 為什麼是 shutdown，不是 close
     *
     * `ParcelFileDescriptor.fromSocket().detachFd()` 是 **dup** 語意：同一個 socket
     * 有兩個 fd —— Java 的 `Socket` 持有原生 fd，C 層持有副本（見 conn_finalize 的
     * [根因修復 v2] 註解）。只 `close()` 任一邊，另一邊會讓描述存活成 CLOSE_WAIT
     * 幽靈、留在 epoll 永久就緒，過去就是這樣引爆 level-triggered 事件風暴與 SIGSEGV。
     *
     * `shutdownInput()/shutdownOutput()` 作用在 **socket 本身**，所有 dup 共用：
     * C 層 worker 的 recv 會讀到 EOF、send 會拿到 EPIPE，於是走原本就正確的
     * conn_unref → conn_finalize → 「release_java_socket + close(target_fd)」
     * 雙邊回收流程，client_fd 也一併關閉，客戶端收到 FIN 後自然重連。
     * 我們一個 fd 都不 close，因此不會製造幽靈。
     *
     * ## ★ 為什麼還要先設 SO_LINGER(0)（2026-11-12 修）
     *
     * 只 shutdown 不夠。關閉當下送不出去的資料（目標已死、客戶端讀不動）會留在
     * socket 的送佇列裡；`close()` 之後 Linux 把它變成 **orphan socket 在背景繼續
     * 重傳**，RTO 指數退避一路拉到 120 秒。實測（rodin / A15，換 IP 三～四次後）：
     *
     *   62 條 orphan、63 條 FIN-WAIT-1、**積壓 69.3 MB 送不出去的資料**，
     *   `/proc/net/sockstat` 的 TCP mem 從 ~0 漲到 84280 頁。
     *
     * 這些 orphan 會把手機的**蜂巢上行**當成重傳通道持續灌資料 —— 下行 ACK 因此
     * 排不出去，每條新連線的 cwnd 長不起來（實測單條 TCP 卡在 ~290 KB/s，
     * 多條並行各 290 KB/s，speedtest 十幾條流加起來剛好 ~40 Mbps）。
     * 這也是「換 IP 沒用、等一陣子自己好、重開機最徹底」的成因：
     * orphan 只能等重傳次數耗盡，reboot 才一次清空。
     *
     * `SO_LINGER(0)` 讓 close 直接送 RST 並丟棄佇列，不會產生 orphan；
     * 客戶端收到 RST 立刻結束（不再留 CLOSE_WAIT），重連即走新出口。
     * 換 IP 當下那批資料本來就送不完（目標連線已隨舊 PDP 消失），丟掉是正確的。
     *
     * UDP（`DatagramSocket`）刻意跳過：它沒有 shutdown，硬 close 會踩到同一個 dup
     * 陷阱；UDP session 本來就有 idle timeout，交給既有機制回收。
     *
     * @return 被切斷的 TCP 出口連線數
     */
    fun resetStaleConnections(reason: String): Int {
        if (!isProxyRunning || stopRequested) return 0
        var reset = 0
        var aborted = 0
        for (obj in activeSockets.values) {
            val s = obj as? java.net.Socket ?: continue
            // 先掛 SO_LINGER(0)：關閉時 RST 並丟棄佇列，避免變成 orphan 在蜂巢上
            // 重傳（見上方說明）。設定失敗不影響 shutdown 的原有行為。
            try {
                s.setSoLinger(true, 0)
                aborted++
            } catch (e: Exception) {
                Log.w(TAG, "setSoLinger(0) 失敗，該連線關閉時可能留下 orphan", e)
            }
            try { s.shutdownInput() } catch (e: Exception) {}
            try { s.shutdownOutput() } catch (e: Exception) {}
            reset++
        }
        Log.w(TAG, "[$reason] shut down $reset in-flight TCP egress socket(s) " +
            "(linger0=$aborted); clients will reconnect on the new cellular egress " +
            "(map=${activeSockets.size})")
        return reset
    }

    /**
     * 等同於使用者手動「停止代理 → 一鍵開啟」：重新取得新的行動網路並重建代理，
     * 但不會停止服務與前台通知。
     */
    private fun restartProxy(port: Int) {
        if (stopRequested || isRestarting || engineStarting || !isProxyRunning) return
        isRestarting = true
        restartCount++
        updateStatus(ProxyStatus.RESTARTING)
        serviceScope.launch {
            try {
                Log.w(TAG, "開始重建代理：停止舊代理並釋放舊 socket...")
                isProxyRunning = false
                proxyPaused = false
                stopNativeEngineSafely()
                activeSockets.values.forEach { 
                    if (it is Closeable) try { it.close() } catch (e: Exception) {} 
                }
                activeSockets.clear()
                dnsCache.clear()
                cellularNetwork = null
                lanBindAddrs = null
                
                val nm = getSystemService(NotificationManager::class.java)
                nm.notify(NOTIFICATION_ID, createNotification(getString(R.string.notification_restarting), getString(R.string.notification_restarting)))
                
                startProxy(port)
            } finally {
                isRestarting = false
            }
        }
    }
    
    // 註：行動網路失效不再「停止引擎」。listener 綁的是 LAN 位址，與蜂巢式無關；
    // 由 handleNetworkChange 切換新連線要用的 Network 即可，既有連線讓 worker 自然回收。
    
    // 健康檢查端點：依序嘗試，任一成功即視為網路健康。gstatic 在部分地區可能無法連通
    // （Google 網域被封鎖），因此補上非 Google 的備援端點，避免誤判「5G 斷線」進而
    // 觸發不必要的代理重建。
    private val healthCheckUrls = listOf(
        "http://connectivitycheck.gstatic.com/generate_204",
        "http://captive.apple.com/hotspot-detect.html",
        "http://connect.rom.miui.com/generate_204"
    )

    /**
     * 只做 bindSocket、不做連線：驗證系統肯不肯把這個網路當成本 App 的出口。
     *
     * 刻意不順便做連通性探測 —— 那會把「地區性被封鎖的探測端點」變成啟動的硬條件
     * （gstatic / apple / miui 三個端點在某些網路下全不通，但代理其實可用）。
     * bind 是本地操作、毫秒級，而且正好就是 VPN 接管路由時會失敗的那一步
     * （實機 log: "Binding socket to network 176 failed: EPERM"），
     * 所以它比「掃描有沒有 VPN 網路」更貼近我們真正想知道的事：能不能出去。
     */
    private fun canBindCellularEgress(network: android.net.Network): Boolean {
        val probe = java.net.Socket()
        return try {
            network.bindSocket(probe)
            true
        } catch (e: Exception) {
            Log.w(TAG, "蜂巢式出口綁定探測失敗: ${e.javaClass.simpleName}: ${e.message}")
            false
        } finally {
            try { probe.close() } catch (e: Exception) {}
        }
    }

    private fun checkNetworkHealth(network: android.net.Network): NetworkHealthStatus {
        val cm = connectivityManager
        val caps = try { cm.getNetworkCapabilities(network) } catch (e: Exception) { null }
        val hasInternet = caps != null &&
            caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)

        // 先做 VPN 真正會破壞的那一步：把 socket 綁到蜂巢式出口。
        // 舊版把「caps 異常」與「探測端點全失敗」都直接歸咎給 VPN，於是只要系統裡
        // 有任何 VPN 網路（例如同機並存的 5G Proxy Client），5G 真的斷線也會被判成
        // BLOCKED_BY_VPN 而永不自動重建。現在一律以 bind 探測為判據，並且要求蜂巢式
        // 仍被系統驗證可用（VALIDATED）才敢把失敗歸給 VPN —— 詳見 NetworkHealthClassifier。
        val bindOk = hasInternet && canBindCellularEgress(network)
        val probeOk = bindOk && healthProbeSucceeds(network)

        return NetworkHealthClassifier.classify(
            hasInternetCapability = hasInternet,
            cellularValidated = caps?.hasCapability(
                android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED
            ) == true,
            bindSucceeded = bindOk,
            vpnActive = VpnDetector.isVpnActive(cm),
            probeSucceeded = probeOk
        )
    }

    /**
     * 依序嘗試健康檢查端點，任一「有收到回應」即視為通過。
     *
     * 三件事跟舊版不同：
     *
     * 1. **只問「有沒有收到回應」**（[HealthProbe.isReachable]）。舊版讀到一個 byte
     *    就當健康，結論一樣但過程要靠「讀 body」；現在只取狀態行，不讀 body。
     *    刻意不分類回應內容（302、電信商導頁、204 帶 body）：那些都證明資料平面活著，
     *    而重建代理對它們一個都修不了。真正該判失敗的是「一個位元組都沒回來」，
     *    也就是 issue #8 的形態。
     * 2. **上次成功的端點排最前面**（[HealthProbe.order]）。固定順序會讓「第一個
     *    端點被封鎖」的地區每一輪都白吃一次 timeout，閒置時每 15 秒一次、一天數千次。
     * 3. **總預算**（[HEALTH_PROBE_BUDGET_MS]）：三個端點各 3 秒連線 + 3 秒讀取，
     *    最壞 18 秒比 15 秒的檢查週期還長，資料平面卡住時迴圈會退化成連續探測。
     *
     * 失敗原因寫進 [lastHealthProbeDetail]：`FAILED (3/3)` 本身分不出「端點被地區
     * 封鎖」、「被導頁攔住」與「真的收不到位元組」，而這三者的處置完全不同。
     */
    private fun healthProbeSucceeds(network: android.net.Network): Boolean {
        val startedAt = System.currentTimeMillis()
        val deadline = startedAt + HEALTH_PROBE_BUDGET_MS
        val order = HealthProbe.order(healthCheckUrls, lastHealthSuccessUrl)
        val replies = ArrayList<HealthProbe.Reply>(order.size)

        for (url in order) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) {
                replies.add(HealthProbe.Reply(url, error = "budget"))
                continue
            }
            val attemptStartedAt = System.currentTimeMillis()
            val reply = probeOne(
                network,
                url,
                remaining.coerceAtMost(HEALTH_PROBE_ENDPOINT_TIMEOUT_MS).toInt(),
                attemptStartedAt
            )
            replies.add(reply)
            if (HealthProbe.isReachable(reply)) {
                lastHealthSuccessUrl = url
                lastHealthProbeDetail = HealthProbe.summarize(replies, order) +
                    " (${System.currentTimeMillis() - startedAt}ms)"
                return true
            }
        }

        lastHealthProbeDetail = HealthProbe.summarize(replies, order) +
            " (${System.currentTimeMillis() - startedAt}ms)"
        return false
    }

    /**
     * 對單一端點發一次請求並把結果正規化成 [HealthProbe.Reply]。
     *
     * 只取狀態行，**不讀 body**。我們要的答案只有「有沒有回應」，內容一概不需要；
     * 導頁可能是整頁 HTML，讀它只是白白消耗流量。
     *
     * 關閉 `instanceFollowRedirects` 也不是為了分類（302 一樣算通），而是不要
     * 為了跟隨轉址而多發一次請求。
     */
    private fun probeOne(
        network: android.net.Network,
        url: String,
        timeoutMs: Int,
        startedAt: Long
    ): HealthProbe.Reply {
        var connection: java.net.HttpURLConnection? = null
        return try {
            connection = network.openConnection(java.net.URL(url)) as java.net.HttpURLConnection
            connection.connectTimeout = timeoutMs
            connection.readTimeout = timeoutMs
            connection.instanceFollowRedirects = false
            HealthProbe.Reply(
                url = url,
                code = connection.responseCode,
                error = null,
                elapsedMs = System.currentTimeMillis() - startedAt
            )
        } catch (e: Exception) {
            HealthProbe.Reply(
                url = url,
                code = null,
                error = e.javaClass.simpleName,
                elapsedMs = System.currentTimeMillis() - startedAt
            )
        } finally {
            try { connection?.disconnect() } catch (_: Exception) {}
        }
    }

    /** 最多讀 [max] bytes 後停止（不用 `readNBytes`：那要 API 33）。 */
    /**
     * 序列化 native 引擎的停止：stopProxy 的協程（IO）、pauseProxy/restartProxy
     * 與 onDestroy（主執行緒）可能同時呼叫，而 native_stop_socks5_server 本身
     * 非執行緒安全（兩個執行緒同時通過 running 檢查會對同一 pthread double join）。
     */
    @Synchronized
    private fun stopNativeEngineSafely() {
        try {
            NativeEngine.stopSocks5Server()
        } catch (e: Exception) {
            Log.e(TAG, "stopSocks5Server failed", e)
        }
    }

    private fun stopProxy() {
        // 停止旗標必須在所有 guard 之前設定：isProxyRunning 要等啟動協程實際
        // 開始執行才會為 true，若停止指令落在這個視窗內，早退 guard 會吞掉
        // 停止意圖，代理在使用者按下停止後照常啟動。startProxy 的各個檢查點
        // 會讀取此旗標自行退出。
        stopRequested = true
        loopsJob?.cancel(); loopsJob = null
        if (!isProxyRunning && !proxyPaused) {
            // 服務可能是被本 STOP intent 建立的（先前早已停止）：直接收掉，
            // 否則 onCreate 拿走的 wakelock 與服務本身永遠不會釋放
            isServiceRunning = false
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        isProxyRunning = false
        proxyPaused = false
        isServiceRunning = false
        lastErrorMessage = null
        updateStatus(ProxyStatus.STOPPED)
        serviceScope.launch {
            try {
                appendEngineStatsToFile() // 停止前記錄最後一筆 stats
                stopNativeEngineSafely()
                networkManager.releaseCellularNetwork()
                cellularNetwork = null
                lanBindAddrs = null
                
                activeSockets.values.forEach { 
                    if (it is Closeable) try { it.close() } catch(e: Exception){} 
                }
                activeSockets.clear()
                dnsCache.clear()
                
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            } catch (e: Exception) { stopSelf() }
        }
    }
    
    /**
     * [偵測落檔] 把 native 引擎的生命週期計數器 snapshot 寫進滾動檔案。
     * 每 5 分鐘與停止前各寫一次；檔案超過上限時砍半保留最新，避免長期使用無限長大。
     */
    @Synchronized
    private fun appendEngineStatsToFile() {
        if (!NativeEngine.isLibraryLoaded()) return
        val stats = NativeEngine.safeGetStats()
        if (stats == "not running" || stats == "native library not loaded" || stats == "stats unavailable") return
        // 附上 UDP 網域解析計數：drop/qfull/jobfull/lost 非 0 就代表有 frame 沒送出去，
        // 而這種事過去完全不留痕跡。字串為純 ASCII，不影響下方的 char/byte 等長假設。
        val dns = NativeEngine.safeGetDnsStats()
        // [拆除診斷] 再附上 UDP session 拆除的分類計數。short（存活不到 1 秒就拆）
        // 持續增加就代表客戶端在反覆重建會話 —— 這正是逐行 log 想抓的東西，
        // 但這裡不必開 log、不必接 adb 就有，且計數是永遠開啟的。
        val udpClose = NativeEngine.safeGetUdpCloseStats()
        val line = "${statsTimeFormat.format(java.util.Date())} $stats | dns: $dns | udp_close: $udpClose\n"
        try {
            engineStatsFile.appendText(line)
            val content = engineStatsFile.readText()
            // 統計行皆為 ASCII，char 數 == byte 數；統一以 content 長度判斷與截斷，
            // 避免 file.length()（bytes）與 substring（chars）混用。
            if (content.length > STATS_LOG_MAX_BYTES) {
                engineStatsFile.writeText(content.takeLast(STATS_LOG_KEEP_BYTES.toInt()))
            }
        } catch (e: Exception) {
            Log.e(TAG, "engine stats 落檔失敗", e)
        }
    }

    private fun createSocketBoundToNetwork(host: String, port: Int, isUdp: Boolean): Int {
        val network = cellularNetwork ?: return -1
        // 換 IP / PDN 重建後舊 Network 物件會失效，直接 bindSocket 會 EPERM
        // （實機 log: "Binding socket to network 176 failed: EPERM"）。先驗證仍具
        // INTERNET 能力，失效就快速失敗讓 client 重試，而不是每次拋例外、連帶讓
        // PublicIPChecker 也失敗（UI 因此顯示不出行動網路 IP）。
        val caps = try { connectivityManager.getNetworkCapabilities(network) } catch (e: Exception) { null }
        if (caps == null || !caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
            return -1
        }
        return try {
            if (isUdp) {
                // 雙棧 UDP socket：IPv4-only 的 DatagramSocket 無法對 IPv6 目標 sendto
                // (EAFNOSUPPORT)，會讓「走代理的 IPv6 UDP/DNS」整段靜默失敗。
                // 綁定 IPv6 ANY (::) 在 Android/Linux 預設即為雙棧 (bindv6only=0)
                val ds = try {
                    java.net.DatagramSocket(
                        java.net.InetSocketAddress(java.net.InetAddress.getByName("::"), 0)
                    )
                } catch (e: Exception) {
                    java.net.DatagramSocket()
                }
                try {
                    // [UDP 緩衝] 與 TCP 出口同等對待。DatagramSocket 在建構時就已 bind，
                    // 但 Linux 的 SO_RCVBUF/SO_SNDBUF 不受 bind 限制（與 TCP connect 後
                    // 鎖死不同）—— 已在 Debian 6.12 實測：bind 後設定仍會生效，只受
                    // net.core.rmem_max 夾限。設定失敗不該讓整條 UDP session 建不起來，
                    // 但也不能靜默：降級要出聲。
                    try {
                        ds.receiveBufferSize = SOCKET_BUFFER_BYTES
                        ds.sendBufferSize = SOCKET_BUFFER_BYTES
                    } catch (e: Exception) {
                        Log.w(TAG, "UDP socket 緩衝設定失敗，沿用系統預設", e)
                    }
                    network.bindSocket(ds)
                    val pfd = android.os.ParcelFileDescriptor.fromDatagramSocket(ds)
                    val fd = pfd.detachFd()
                    activeSockets[fd] = ds
                    fd
                } catch (e: Exception) {
                    // bindSocket / fromDatagramSocket 失敗時 ds 尚未交給 activeSockets，
                    // 必須在此關閉，否則外層 catch 只記錄、fd 就洩漏了。
                    try { ds.close() } catch (e2: Exception) {}
                    throw e
                }
            }
            else {
                val addresses = resolveWithCache(network, host)
                if (addresses.isEmpty()) return -1
                // [穩定性修復] 並行競速連線（Happy Eyeballs）：
                // 行動網路不穩時，舊版「逐個位址序列嘗試」會把逾時疊加
                // （例：2×3000ms IPv4 + 2×1500ms IPv6 = 9 秒，最終全部失敗 → REP=4），
                // 且弱訊號下單一位址的 SYN 容易丟失。改為同時對所有位址發起連線，
                // 最先成功者勝出、其餘立即關閉 —— 最壞延遲從「總和」變成「單次逾時」，
                // 成功率大幅提升。
                // resolveWithCache 已 IPv6 優先排序；依家族分割：IPv6 先行、IPv4 延後
                val ipv6 = addresses.filter { it is java.net.Inet6Address }
                val ipv4 = addresses.filter { it is java.net.Inet4Address }

                val winner = java.util.concurrent.atomic.AtomicReference<java.net.Socket>()
                val latch = java.util.concurrent.CountDownLatch(1)
                // [根因修復 2026-08-23] abandoned：主執行緒逾時放棄後，稍晚才連上的
                // 「遲到勝者」必須自行關閉，否則成為無人持有的洩漏 socket
                // （電信商 IPv4 黑洞期間每次逾時都會製造一個，長時間運行下
                //   FDSize 衝上 16384 的元兇之一）
                val abandoned = java.util.concurrent.atomic.AtomicBoolean(false)
                val connectTimeout = 2000L
                val overallDeadline = connectTimeout + 500L

                HappyEyeballs.race(
                    first = ipv6,
                    deferred = ipv4,
                    staggerMs = HappyEyeballs.DEFAULT_CONNECTION_ATTEMPT_DELAY_MS,
                    winner = winner,
                    abandoned = abandoned,
                    latch = latch,
                    dispatch = { run -> connectExecutor.execute(run) },
                    scheduler = { delay, run -> happyEyeballsScheduler.schedule(run, delay, java.util.concurrent.TimeUnit.MILLISECONDS) },
                    connect = { addr ->
                        val candidate = java.net.Socket()
                        try {
                            candidate.receiveBufferSize = SOCKET_BUFFER_BYTES
                            candidate.sendBufferSize = SOCKET_BUFFER_BYTES
                            candidate.tcpNoDelay = true
                            network.bindSocket(candidate)
                            candidate.connect(java.net.InetSocketAddress(addr, port), connectTimeout.toInt())
                            candidate
                        } catch (e: Exception) {
                            try { candidate.close() } catch (e2: Exception) {}
                            null
                        }
                    },
                    close = { s -> try { s.close() } catch (e: Exception) {} }
                )

                val got = try {
                    latch.await(overallDeadline, java.util.concurrent.TimeUnit.MILLISECONDS)
                } catch (e: InterruptedException) {
                    false
                }
                val socket = winner.get()
                if (!got || socket == null) {
                    // 全部失敗/逾時：標記放棄後短暫等待，收回「恰在旗標生效前
                    // 贏得 CAS 的遲到勝者」（否則它成為無人持有的洩漏 socket）
                    abandoned.set(true)
                    Thread.sleep(50)
                    winner.getAndSet(null)?.let {
                        try { it.close() } catch (e: Exception) {}
                        android.util.Log.i("FdAudit", "late winner closed")
                    }
                    return -1
                }
                val pfd = try {
                    android.os.ParcelFileDescriptor.fromSocket(socket)
                } catch (e: Exception) {
                    // 勝出的 socket 尚未交給 activeSockets，失敗時必須自行關閉
                    try { socket.close() } catch (e2: Exception) {}
                    return -1
                }
                val fd = pfd.detachFd()
                activeSockets[fd] = socket
                if (isDebuggable) android.util.Log.d("FdAudit", "created fd=$fd map=${activeSockets.size}")
                fd
            }
        } catch (e: Exception) {
            android.util.Log.e("FdAudit", "createSocket exception: ${e.javaClass.simpleName}: ${e.message}")
            -1
        }
    }

    private fun isNativeThreadAlive(): Boolean {
        // [item6] 直接讀 C 層 atomic 旗標，取代每 10 秒開一條真實 TCP 連線
        // （舊做法每次都會 spawn 一條 handshake 執行緒，造成無謂開銷）
        return try {
            NativeEngine.isSocks5ServerRunning()
        } catch (e: Exception) {
            false
        }
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        stopRequested = true
        isProxyRunning = false
        proxyPaused = false
        loopsJob?.cancel(); loopsJob = null
        isServiceRunning = false
        // 兜底清理：服務可能未經 ACTION_STOP_PROXY 就被銷毀（系統回收等），
        // 之後 serviceScope 已取消、stopProxy 的清理協程不會再執行，
        // 必須在此同步釋放 native 引擎與所有資源，否則殭屍 listener 會持續佔用埠號。
        // 引擎停止後才可清空 onSocketClosed —— 排空期間 native 執行緒仍需靠它關 fd。
        appendEngineStatsToFile() // 停止前記錄最後一筆 stats
        stopNativeEngineSafely()
        NativeEngine.socketProvider = null
        NativeEngine.onSocketClosed = null
        NativeEngine.hostResolver = null
        activeSockets.values.forEach {
            if (it is Closeable) try { it.close() } catch (e: Exception) {}
        }
        activeSockets.clear()
        try { networkManager.releaseCellularNetwork() } catch (e: Exception) {}
        cellularNetwork = null
        lanBindAddrs = null
        // [失敗訊息可見性] failStop() 剛把 FAILED + lastErrorMessage 推給 UI，緊接著
        // stopSelf() 就會走到這裡。若無條件改回 STOPPED，UI 上的失敗文字只存活一個
        // frame（使用者實測「只閃過幾毫秒，只看到服務已停止」），錯誤原因等於被吞掉。
        // FAILED 是終態：保留它，讓錯誤訊息留在畫面上；下一次 startProxy()/stopProxy()
        // 會清掉 lastErrorMessage 並重新設定狀態，屆時自然復位。
        if (currentStatus != ProxyStatus.FAILED) {
            updateStatus(ProxyStatus.STOPPED)
        }
        serviceScope.cancel()
        happyEyeballsScheduler.shutdownNow()
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }
}