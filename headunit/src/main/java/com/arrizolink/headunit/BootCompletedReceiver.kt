package com.arrizolink.headunit

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 车机开机与覆盖安装广播接收器：
 * 车机启动后自动拉起 CarLifeEntryService，提供边缘悬浮入口与 Jovi InCar 自动直连待命。
 */
class BootCompletedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            return
        }
        val shouldStart = CarLifeSessionHolder.isAutoConnectEnabled(context) ||
            CarLifeSessionHolder.isFloatingEntryEnabled(context)
        if (shouldStart) {
            AppLog.info("Boot", "收到系统广播 ($action)，启动车机入口与 CarLife 待命服务")
            CarLifeEntryService.startOrUpdate(context, CarLifeEntryService.ACTION_REFRESH_CONFIG)
        }
    }
}
