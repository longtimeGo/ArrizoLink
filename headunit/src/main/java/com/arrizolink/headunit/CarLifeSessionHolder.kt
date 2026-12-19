package com.arrizolink.headunit

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 进程级 CarLife 会话持有器与偏好设置中心：
 * 让 MainActivity 与 CarLifeEntryService 共享同一个 CarLifeHeadunitReceiver，
 * 返回原厂桌面时不断开音乐/导航，后台自动连上手机后也可直接把已建链会话无缝交给前端 SurfaceView。
 */
object CarLifeSessionHolder {
    const val PREFS_NAME = "arrizolink_headunit_prefs"
    const val KEY_AUTO_CONNECT_CARLIFE = "auto_connect_carlife"
    const val KEY_ENABLE_FLOATING_ENTRY = "enable_floating_entry"
    const val KEY_IMMERSIVE_FULLSCREEN = "carlife_immersive_fullscreen"
    const val KEY_AVOID_LEFT_AVATAR = "carlife_avoid_left_avatar"
    const val KEY_KEEP_CONN_ON_HOME = "keep_conn_on_home"
    const val KEY_ENABLE_VEHICLE_MIC = "enable_vehicle_mic"
    const val KEY_ENCRYPT_VR_MIC = "encrypt_vr_mic"
    const val LEFT_AVATAR_MARGIN_PX = 192
    const val KEY_MANUAL_PHONE_IP = "manual_phone_ip"
    const val KEY_LAST_WINDOW_WIDTH = "last_window_width"
    const val KEY_LAST_WINDOW_HEIGHT = "last_window_height"

    private val lock = Any()
    @Volatile
    private var receiverInstance: CarLifeHeadunitReceiver? = null

    val isUiInForeground = AtomicBoolean(false)

    fun get(context: Context): CarLifeHeadunitReceiver {
        receiverInstance?.let { return it }
        synchronized(lock) {
            receiverInstance?.let { return it }
            val created = CarLifeHeadunitReceiver(context.applicationContext)
            receiverInstance = created
            return created
        }
    }

    fun isAutoConnectEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUTO_CONNECT_CARLIFE, true)

    fun isFloatingEntryEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLE_FLOATING_ENTRY, true)

    fun isImmersiveFullscreenEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_IMMERSIVE_FULLSCREEN, true)

    fun isAvoidLeftAvatarEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_AVOID_LEFT_AVATAR, true)

    fun isKeepConnOnHomeEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_KEEP_CONN_ON_HOME, true)

    /** 默认关闭实验性车机麦克风，避免在未验证前对原厂小奇造成任何干扰 */
    fun isVehicleMicEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLE_VEHICLE_MIC, false)

    /** 语音上行 9242 PCM 是否跟随加密通道（vivo Jovi InCar 9240 PCM 为明文，默认关闭并支持设置页一键切换对比实测） */
    fun isEncryptVrMicEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENCRYPT_VR_MIC, false)

    fun isVehicleMicReady(context: Context): Boolean {
        if (!isVehicleMicEnabled(context)) return false
        return ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
    }

    fun getManualPhoneIp(context: Context): String =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_MANUAL_PHONE_IP, "")
            ?.trim()
            .orEmpty()

    fun saveManualPhoneIp(context: Context, ip: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_MANUAL_PHONE_IP, ip.trim())
            .apply()
    }

    fun setBoolean(context: Context, key: String, value: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(key, value)
            .apply()
    }

    /**
     * 记录车机实际可用窗口尺寸（如 1533x720 或隐藏系统栏后的 1920x720），
     * 供自动直连时计算 16 像素对齐的目标编码分辨率（1520x720 / 1920x720）。
     */
    fun saveWindowSize(context: Context, width: Int, height: Int) {
        if (width < 800 || height < 480) return
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_LAST_WINDOW_WIDTH, width)
            .putInt(KEY_LAST_WINDOW_HEIGHT, height)
            .apply()
    }

    fun preferredCarLifeSize(context: Context): Pair<Int, Int> {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val rawW = prefs.getInt(KEY_LAST_WINDOW_WIDTH, 1920)
        val rawH = prefs.getInt(KEY_LAST_WINDOW_HEIGHT, 720)
        val effectiveW = if (isAvoidLeftAvatarEnabled(context) && rawW >= 1800) {
            rawW - LEFT_AVATAR_MARGIN_PX
        } else {
            rawW
        }
        val alignedW = ((effectiveW.coerceIn(800, 1920) / 16) * 16).coerceAtLeast(800)
        val alignedH = ((rawH.coerceIn(480, 1080) / 16) * 16).coerceAtLeast(480)
        return alignedW to alignedH
    }
}
