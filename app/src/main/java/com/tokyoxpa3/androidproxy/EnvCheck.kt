package com.tokyoxpa3.androidproxy

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.provider.Settings

/**
 * 開機環境自我檢查：把「休眠被殺」「蜂巢被釋放」「5G 被降級」這些要使用者
 * 自己去翻四層設定頁的坑，變成一張看得懂、點得動的清單。
 *
 * 刻意只做**唯讀探測**：這裡的每一項在 Android 上都沒有一般 App 可用的寫入 API
 * （背景自啟動、5G 智慧省電是廠商私有 key；行動數據一律保持啟用要
 * `WRITE_SECURE_SETTINGS`）。與其假裝能代改，不如誠實顯示狀態 + 一鍵跳頁。
 *
 * 讀不到的 key 一律回報 UNKNOWN，**不當成失敗**：同一個 key 在不同廠牌／版本
 * 可能不存在，把它算成 FAIL 會讓一支完全正常的機器看起來滿江紅，反而製造誤報。
 */
object EnvCheck {

    enum class Level { PASS, WARN, FAIL, INFO }

    /** 該項目的修正入口。NONE = 只能說明，或已在正常狀態。 */
    enum class Fix { NONE, BATTERY, AUTOSTART, DEVELOPER, PRIVATE_DNS }

    data class Item(
        val level: Level,
        val title: String,
        val detail: String,
        val fix: Fix = Fix.NONE,
        /** 給診斷報告用的 `key=value`，不翻譯。空字串代表不列入摘要。 */
        val raw: String = ""
    )

    // ---- 系統設定 key（皆為唯讀） ----
    // 這些都是「有就讀、沒有就當未知」的字串鍵；硬編在程式裡而不是用
    // Settings.Global.XXX 常數，因為其中兩個在 AOSP 是 @hide，另一個是廠商私有。
    private const val KEY_MOBILE_DATA_ALWAYS_ON = "mobile_data_always_on"
    private const val KEY_PRIVATE_DNS_MODE = "private_dns_mode"
    private const val KEY_PRIVATE_DNS_SPECIFIER = "private_dns_specifier"

    /** HyperOS / MIUI 的「5G 智慧省電」。實測 `0=關 1=開`，其他機型通常沒有這個鍵。 */
    private const val KEY_5G_SAVE_MODE = "power_center_5g_save_mode"

    fun run(context: Context): List<Item> = listOf(
        battery(context),
        mobileDataAlwaysOn(context),
        fiveGSave(context),
        cellularEgress(context),
        lanInterface(context),
        privateDns(context),
        service(context),
        freeze(context)
    )

    /** 一行原始值，附在診斷報告裡 —— 回報問題時這一行就能排除一半的猜測。 */
    fun summaryLine(items: List<Item>): String =
        items.mapNotNull { it.raw.takeIf { r -> r.isNotEmpty() } }
            .joinToString(" ")
            .ifEmpty { "unavailable" }

    /** 最嚴重的等級，決定 UI 上那顆按鈕要不要變色。 */
    fun worst(items: List<Item>): Level = when {
        items.any { it.level == Level.FAIL } -> Level.FAIL
        items.any { it.level == Level.WARN } -> Level.WARN
        else -> Level.PASS
    }

    // ------------------------------------------------------------------

    /**
     * 電池優化白名單。這是四項裡唯一「已完全自動化」的：
     * `ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` 按一下確認即完成。
     *
     * 實測 MIUI 的「省電策略＝無限制」寫的就是這張標準 Doze 白名單
     * （`dumpsys deviceidle whitelist` 可見 `user,<pkg>`），所以不需要另外教使用者
     * 去點「電池與效能 → 省電策略」那條四層選單。
     */
    private fun battery(c: Context): Item {
        val ok = PowerPermissionHelper.isWhitelisted(c)
        return Item(
            level = if (ok) Level.PASS else Level.WARN,
            title = c.getString(R.string.env_item_battery),
            detail = c.getString(if (ok) R.string.env_battery_ok else R.string.env_battery_warn),
            fix = if (ok) Fix.NONE else Fix.BATTERY,
            raw = "battery=" + if (ok) "unrestricted" else "optimized"
        )
    }

    /**
     * 行動數據一律保持啟用。
     *
     * 只在「Wi-Fi 是預設網路」時才有意義 —— 此時蜂巢是次要網路，若系統把它釋放，
     * 會出現「`bindSocket` 成功、握手成功、資料不回」的形狀（issue #8）。
     * 沒連 Wi-Fi 時這項不影響任何事，降級成 INFO，避免使用者照著紅字亂改。
     */
    private fun mobileDataAlwaysOn(c: Context): Item {
        val value = try {
            Settings.Global.getInt(c.contentResolver, KEY_MOBILE_DATA_ALWAYS_ON, -1)
        } catch (_: Exception) {
            -1
        }
        val wifiDefault = isWifiDefault(c)
        val (level, detailRes, fix) = when {
            value == 1 -> Triple(Level.PASS, R.string.env_always_on_ok, Fix.NONE)
            value == 0 && wifiDefault -> Triple(Level.WARN, R.string.env_always_on_warn, Fix.DEVELOPER)
            value == 0 -> Triple(Level.INFO, R.string.env_always_on_na, Fix.NONE)
            else -> Triple(Level.INFO, R.string.env_always_on_unknown, Fix.NONE)
        }
        return Item(
            level = level,
            title = c.getString(R.string.env_item_always_on),
            detail = c.getString(detailRes),
            fix = fix,
            raw = "always_on=" + when (value) { 1 -> "1"; 0 -> "0"; else -> "?" }
        )
    }

    /**
     * 5G 智慧省電。開啟時閒置會把 NR 降回 LTE —— 那不是省電，是主動製造 attach 變化：
     * 蜂巢介面可能在 ccmni1/ccmni2 之間換、IP 跟著換，代理綁的 Network 物件就失效了。
     * 使用者感受到的是「用一陣子就卡住」。
     *
     * 廠商私有 key，讀不到就說讀不到，不要猜。
     */
    private fun fiveGSave(c: Context): Item {
        val value = try {
            Settings.System.getInt(c.contentResolver, KEY_5G_SAVE_MODE, -1)
        } catch (_: Exception) {
            -1
        }
        val (level, detailRes) = when (value) {
            1 -> Level.WARN to R.string.env_5g_save_warn
            0 -> Level.PASS to R.string.env_5g_save_ok
            else -> Level.INFO to R.string.env_5g_save_unknown
        }
        return Item(
            level = level,
            title = c.getString(R.string.env_item_5g_save),
            detail = c.getString(detailRes),
            fix = Fix.NONE, // 沒有任何合法的代改路徑，也不該由 App 寫廠商私有 key
            raw = "5g_save=" + when (value) { 1 -> "1"; 0 -> "0"; else -> "?" }
        )
    }

    /**
     * 行動網路出口：介面名 + 位址 + 是否 validated。
     *
     * 這三項湊起來就能分辨 issue #8 那種「手機能上網、代理不能」：
     * 有 INTERNET 但沒有 VALIDATED，代表系統自己都還沒打通，不是代理的問題。
     * 介面名（ccmni1/rmnet0…）則是 NR 進出場時最先變的東西。
     */
    private fun cellularEgress(c: Context): Item {
        val cm = try {
            c.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        } catch (_: Exception) {
            null
        }
        val network = cm?.let { manager ->
            try {
                manager.allNetworks.firstOrNull { n ->
                    val caps = manager.getNetworkCapabilities(n) ?: return@firstOrNull false
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
                        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                        !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                }
            } catch (_: Exception) {
                null
            }
        }
        if (cm == null || network == null) {
            return Item(
                level = Level.FAIL,
                title = c.getString(R.string.env_item_egress),
                detail = c.getString(R.string.env_egress_none),
                raw = "egress=none"
            )
        }
        val caps = cm.getNetworkCapabilities(network)
        val lp = cm.getLinkProperties(network)
        val iface = lp?.interfaceName ?: "-"
        val addr = lp?.linkAddresses
            ?.mapNotNull { it.address?.hostAddress }
            ?.firstOrNull { !it.contains(':') }   // 優先顯示 IPv4，IPv6 太長會撐破版面
            ?: lp?.linkAddresses?.firstOrNull()?.address?.hostAddress
            ?: "-"
        val validated = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        return Item(
            level = if (validated) Level.PASS else Level.WARN,
            title = c.getString(R.string.env_item_egress),
            detail = c.getString(
                if (validated) R.string.env_egress_ok else R.string.env_egress_warn,
                iface, addr
            ),
            raw = "egress=$iface/$addr/" + if (validated) "validated" else "unvalidated"
        )
    }

    /**
     * 私人 DNS（DoT）。只有 `hostname`（嚴格模式）才值得警告：那個主機若在行動網路上
     * 解不開（例如指向只在家用網路裡存在的 MagicDNS 名稱），整台機器的 DNS 都會掛，
     * 但 ping IP 是通的 —— 極難自行察覺。
     */
    private fun privateDns(c: Context): Item {
        val mode = try {
            Settings.Global.getString(c.contentResolver, KEY_PRIVATE_DNS_MODE)
        } catch (_: Exception) {
            null
        }
        val specifier = try {
            Settings.Global.getString(c.contentResolver, KEY_PRIVATE_DNS_SPECIFIER)
        } catch (_: Exception) {
            null
        }
        val strict = mode == "hostname"
        return Item(
            level = if (strict) Level.WARN else Level.PASS,
            title = c.getString(R.string.env_item_dns),
            detail = if (strict) {
                c.getString(R.string.env_dns_warn, specifier ?: "?")
            } else {
                c.getString(R.string.env_dns_ok)
            },
            fix = if (strict) Fix.PRIVATE_DNS else Fix.NONE,
            raw = "private_dns=" + (mode ?: "?")
        )
    }

    private fun service(c: Context): Item {
        val running = Socks5ProxyService.isServiceRunning
        return Item(
            level = if (running) Level.PASS else Level.INFO,
            title = c.getString(R.string.env_item_service),
            detail = c.getString(if (running) R.string.env_service_running else R.string.env_service_stopped),
            raw = "service=" + if (running) "running" else "stopped"
        )
    }

    /**
     * 行程有沒有被系統暫停過。
     *
     * 這一項是「螢幕關掉就沒網路、點亮又好了」的分界線，而且是本 App 唯一
     * 能自己量出來的證據（見 [Socks5ProxyService.freezeCount]）：
     *
     *  - 有停擺 → App 根本沒被排程（廠商凍結／背景限制）。改網路設定、換 5G/4G
     *    都不會有用，只能把 App 加進白名單，所以導向「自啟動／背景執行」。
     *  - 沒停擺 → 節拍連續，代表問題在網路或熱點那一側，往其他項目看。
     *
     * 統計是累計的，不隨「開始代理」歸零（1.9.1 起）；用「距今多久」判斷是否已改善。
     */
    private fun freeze(c: Context): Item {
        val running = Socks5ProxyService.isServiceRunning
        val count = Socks5ProxyService.freezeCount
        val lastSec = Socks5ProxyService.lastFreezeMs / 1000
        val (level, base) = when {
            !running -> Level.INFO to c.getString(R.string.env_freeze_na)
            count == 0 -> Level.PASS to c.getString(R.string.env_freeze_ok)
            else -> Level.WARN to c.getString(R.string.env_freeze_warn, count, lastSec)
        }
        // 有停擺時附上「這台機器上實際要點哪裡」。深連結在 vivo 上實測全部 not found，
        // 只能退回 App 詳情頁，所以文字指引才是真正能讓他動手的東西。
        val hint = if (count > 0) brandHint(c) else null
        return Item(
            level = level,
            title = c.getString(R.string.env_item_freeze),
            detail = if (hint != null) "$base\n$hint" else base,
            // 停擺是背景限制造成的，能給的唯一入口就是廠商的自啟動／背景執行管理頁
            fix = if (running && count > 0) Fix.AUTOSTART else Fix.NONE,
            raw = Socks5ProxyService.freezeSummary()
        )
    }

    /**
     * 客戶端（PC／平板）連不進來時，問題可能在這一側。
     *
     * 熱點是 SoftAp，關閉時不會送 `onLost`，listener 會一直綁在已消失的 IP 上 ——
     * 本機看起來一切正常（蜂巢在、狀態 RUNNING、探測也通），但外面完全連不進來。
     * 這是「斷網」最容易被誤判成「App 壞了」的一種。
     */
    private fun lanInterface(c: Context): Item {
        val running = Socks5ProxyService.isServiceRunning
        if (!running) {
            return Item(Level.INFO, c.getString(R.string.env_item_lan), c.getString(R.string.env_lan_na), Fix.NONE)
        }
        val missingMs = Socks5ProxyService.instance?.lanMissingForMs() ?: 0L
        val (level, detail) = when {
            missingMs >= 60_000L -> Level.WARN to c.getString(R.string.env_lan_missing, missingMs / 1000)
            missingMs > 0L -> Level.INFO to c.getString(R.string.env_lan_missing, missingMs / 1000)
            else -> Level.PASS to c.getString(R.string.env_lan_ok)
        }
        return Item(
            level = level,
            title = c.getString(R.string.env_item_lan),
            detail = detail,
            fix = Fix.NONE,
            raw = Socks5ProxyService.instance?.lanBindSummary() ?: "unavailable"
        )
    }

    /**
     * 這台機器上「背景執行」實際要點哪裡。
     *
     * 不是為了跳轉（跳轉已經試過了，vivo 全部 not found），而是給一段可以直接
     * 照著點的文字。跨品牌最穩的做法是教人用設定頁的搜尋框，所以優先用關鍵字。
     */
    private fun brandHint(c: Context): String? {
        val brand = (Build.MANUFACTURER ?: "").lowercase()
        return when {
            brand.contains("vivo") || brand.contains("iqoo") ->
                c.getString(R.string.env_freeze_hint_vivo)
            brand.contains("xiaomi") || brand.contains("redmi") || brand.contains("poco") ->
                c.getString(R.string.env_freeze_hint_xiaomi)
            brand.contains("oppo") || brand.contains("realme") || brand.contains("oneplus") ->
                c.getString(R.string.env_freeze_hint_oppo)
            brand.contains("samsung") ->
                c.getString(R.string.env_freeze_hint_samsung)
            else -> null
        }
    }

    /** 目前預設網路是不是 Wi-Fi —— 決定「行動數據一律保持啟用」這一項有沒有意義。 */
    private fun isWifiDefault(c: Context): Boolean {
        return try {
            val cm = c.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val active = cm?.activeNetwork ?: return false
            cm.getNetworkCapabilities(active)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        } catch (_: Exception) {
            false
        }
    }
}
