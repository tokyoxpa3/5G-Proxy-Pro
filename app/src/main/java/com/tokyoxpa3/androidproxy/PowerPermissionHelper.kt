package com.tokyoxpa3.androidproxy

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.app.AlertDialog

object PowerPermissionHelper {

    fun isWhitelisted(context: Context): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            pm.isIgnoringBatteryOptimizations(context.packageName)
        } else {
            true
        }
    }

    fun requestIgnoreBatteryOptimization(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:${context.packageName}")
                    // 從 Activity 出發時不加 NEW_TASK：加了會把系統確認框開在另一個 task，
                    // 使用者按返回是回到桌面而不是回到 App，看起來像「按了沒反應」。
                    if (context !is android.app.Activity) {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                }
                context.startActivity(intent)
            } catch (e: Exception) {
                jumpToSettings(context)
            }
        } else {
            jumpToSettings(context)
        }
    }

    fun showOptimizationDialog(context: Context, onContinue: (() -> Unit)? = null) {
        if (isWhitelisted(context)) {
            val isXiaomi = Build.MANUFACTURER.lowercase().let { 
                it.contains("xiaomi") || it.contains("poco") || it.contains("redmi") 
            }
            
            val message = if (isXiaomi) {
                context.getString(R.string.dialog_whitelist_completed_msg_xiaomi)
            } else {
                context.getString(R.string.dialog_whitelist_completed_msg_default)
            }

            AlertDialog.Builder(context)
                .setTitle(context.getString(R.string.dialog_whitelist_completed_title))
                .setMessage(message)
                .setPositiveButton(context.getString(R.string.btn_check_settings)) { _, _ -> jumpToSettings(context) }
                .setNegativeButton(context.getString(R.string.btn_close), null)
                .show()
        } else {
            val brand = Build.MANUFACTURER.lowercase()
            val (title, message) = getBrandSpecificText(context, brand)

            AlertDialog.Builder(context)
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton(context.getString(R.string.btn_go_settings)) { _, _ -> requestIgnoreBatteryOptimization(context) }
                .setNegativeButton(context.getString(R.string.btn_cancel), null)
                .apply {
                    if (onContinue != null) {
                        setNeutralButton(context.getString(R.string.btn_continue_anyway)) { _, _ -> onContinue() }
                    }
                }
                .show()
        }
    }

    private fun getBrandSpecificText(context: Context, brand: String): Pair<String, String> {
        return when {
            brand.contains("xiaomi") || brand.contains("poco") || brand.contains("redmi") -> {
                context.getString(R.string.dialog_xiaomi_title) to 
                context.getString(R.string.dialog_xiaomi_msg)
            }
            brand.contains("samsung") -> {
                context.getString(R.string.dialog_samsung_title) to 
                context.getString(R.string.dialog_samsung_msg)
            }
            brand.contains("oppo") || brand.contains("realme") || brand.contains("oneplus") -> {
                context.getString(R.string.dialog_oppo_title) to 
                context.getString(R.string.dialog_oppo_msg)
            }
            brand.contains("vivo") -> {
                context.getString(R.string.dialog_vivo_title) to 
                context.getString(R.string.dialog_vivo_msg)
            }
            else -> {
                context.getString(R.string.dialog_default_title) to 
                context.getString(R.string.dialog_default_msg)
            }
        }
    }

    private fun jumpToSettings(context: Context) {
        // 候選鏈集中在 SettingsDeepLink：原本這裡是一份 when(brand) 的品牌對照表，
        // 遇到沒列到的機型就完全沒有出口。改成「依序試 + 保底」之後，
        // 新機型只是往清單加一行，舊路徑失效也只會多試一次就落到 App 詳情頁。
        SettingsDeepLink.batteryOptimization(context)
    }
}