package com.tokyoxpa3.androidproxy

import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings

/**
 * 跳到「廠商自己才有的設定頁」的候選鏈。
 *
 * 為什麼不是 `when (brand)`：
 * 品牌路徑清單是最脆弱的東西 —— HyperOS 一年改兩次選單、同一個品牌的舊機與新機
 * 走不同 Activity。寫死一條路徑，遇到不認得的機型就完全沒有出口。
 *
 * 改成「依序試、第一個成功就停、全失敗退回一定存在的保底頁」之後：
 *  - 加新機型只是往清單多加一行，不必改流程；
 *  - 清單過期（Activity 改名）也只是多試一次就落到保底，不會整個功能失效。
 *
 * ⚠️ 刻意不使用 `resolveActivity()` 判斷：Android 11 的套件可見性會讓它回 null，
 * 但 explicit component 其實仍可能啟動成功 —— 用它判斷會把能用的路徑誤判成不能用。
 * 一律 startActivity + catch。
 */
object SettingsDeepLink {

    /** 依序嘗試候選 Intent；回傳是否有一個真的啟動成功。 */
    private fun open(context: Context, candidates: List<Intent>): Boolean {
        // 從 Activity 出發時**刻意不加** FLAG_ACTIVITY_NEW_TASK：加了會讓設定頁開在
        // 另一個 task，使用者按返回會直接回到桌面，而不是回到本 App —— 那樣
        // 「跳去改設定 → 返回自動複驗」就永遠不會發生（實測按返回掉到 Launcher）。
        // 只有從非 Activity 的 context（Service / Application）才需要 NEW_TASK。
        val fromActivity = context is android.app.Activity
        for (intent in candidates) {
            if (!fromActivity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val what = intent.component?.flattenToShortString() ?: intent.action ?: "?"
            try {
                context.startActivity(intent)
                AppLog.i("SettingsDeepLink", "opened $what (newTask=${!fromActivity})")
                return true
            } catch (e: ActivityNotFoundException) {
                // 這個機型沒有這個 Activity，換下一個
                AppLog.w("SettingsDeepLink", "not found: $what")
            } catch (e: SecurityException) {
                // 有 Activity 但不給外部啟動（廠商鎖），換下一個
                AppLog.w("SettingsDeepLink", "denied: $what (${e.javaClass.simpleName})")
            } catch (e: Exception) {
                // 任何其他失敗都往下試，最後一定還有保底
                AppLog.w("SettingsDeepLink", "failed: $what (${e.javaClass.simpleName}: ${e.message})")
            }
        }
        return false
    }

    private fun comp(pkg: String, cls: String) = Intent().setComponent(ComponentName(pkg, cls))

    /** 本 App 的系統詳情頁。每個 Android 都有，當作所有鏈的保底。 */
    private fun appDetails(context: Context): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            .setData(Uri.fromParts("package", context.packageName, null))

    /**
     * 電池優化 / 省電策略。
     *
     * 先走「直接針對本 App 請求豁免」的官方路徑（`ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`
     * 會跳系統確認框，按一下就設好，不必自己找選單），再退回各家省電頁。
     */
    fun batteryOptimization(context: Context): Boolean {
        val brand = android.os.Build.MANUFACTURER.lowercase()
        val candidates = mutableListOf<Intent>()
        candidates.add(
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                .setData(Uri.parse("package:${context.packageName}"))
        )
        if (brand.contains("xiaomi") || brand.contains("poco") || brand.contains("redmi")) {
            // MIUI 的「省電策略」頁；實測它寫的就是標準 Doze 白名單
            candidates.add(
                comp("com.miui.securitycenter", "com.miui.powercenter.PowerSettingsInternalActivity")
            )
        }
        candidates.add(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        candidates.add(Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS))
        candidates.add(appDetails(context))
        return open(context, candidates)
    }

    /**
     * 背景自啟動 / 後台執行管理。
     *
     * 這一項沒有公開 API（MIUI 用私有 AppOp），只能跳頁讓使用者自己按允許。
     * 清單只是「加分項」，保底永遠是 App 詳情頁。
     */
    fun autoStart(context: Context): Boolean {
        val brand = android.os.Build.MANUFACTURER.lowercase()
        val candidates = mutableListOf<Intent>()
        when {
            brand.contains("xiaomi") || brand.contains("redmi") || brand.contains("poco") -> {
                candidates.add(
                    comp("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")
                )
                candidates.add(
                    comp("com.miui.securitycenter", "com.miui.powercenter.PowerSettingsInternalActivity")
                )
            }
            brand.contains("huawei") -> candidates.add(
                comp("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity")
            )
            brand.contains("honor") -> candidates.add(
                comp("com.hihonor.systemmanager", "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity")
            )
            brand.contains("oppo") || brand.contains("realme") -> {
                candidates.add(
                    comp("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity")
                )
                candidates.add(
                    comp("com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity")
                )
            }
            brand.contains("oneplus") -> candidates.add(
                comp("com.oneplus.security", "com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity")
            )
            brand.contains("vivo") || brand.contains("iqoo") -> {
                // vivo／iQOO 的「凍結」是 Funtouch OS 自己做的，與 Doze 白名單無關：
                // 光設「電池優化＝不限制」還不夠，必須另外允許「自啟動／背景執行」。
                // 這幾頁在 Funtouch 15 上改名過，所以照舊用候選鏈，不要只賭一條。
                candidates.add(
                    comp("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity")
                )
                candidates.add(
                    comp("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager")
                )
                candidates.add(
                    comp("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity")
                )
                candidates.add(
                    comp("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.PurviewTabActivity")
                )
            }
            brand.contains("samsung") -> candidates.add(
                comp("com.samsung.android.lool", "com.samsung.android.sm.ui.battery.BatteryActivity")
            )
            brand.contains("asus") -> candidates.add(
                comp("com.asus.mobilemanager", "com.asus.mobilemanager.powersaver.PowerSaverSettings")
            )
            brand.contains("meizu") -> candidates.add(
                comp("com.meizu.safe", "com.meizu.safe.permission.SecurePermissionActivity")
            )
        }
        candidates.add(appDetails(context))
        return open(context, candidates)
    }

    /**
     * 開發人員選項。「行動數據一律保持啟用」在這一頁裡。
     *
     * 只能跳到頁面，無法直接定位到那一個開關 —— 沒有任何 Intent 能指定單一偏好。
     * 這也是為什麼這項在 App 內只做「偵測 + 跳頁」，不假裝能代改。
     */
    fun developerOptions(context: Context): Boolean = open(
        context,
        listOf(
            Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS),
            Intent(Settings.ACTION_SETTINGS),
        )
    )

    /** 私人 DNS。設定頁存在於 API 28+，舊機退回網路設定。 */
    fun privateDns(context: Context): Boolean = open(
        context,
        listOf(
            Intent("android.settings.PRIVATE_DNS_SETTINGS"),
            Intent(Settings.ACTION_WIRELESS_SETTINGS),
            Intent(Settings.ACTION_SETTINGS),
        )
    )
}
