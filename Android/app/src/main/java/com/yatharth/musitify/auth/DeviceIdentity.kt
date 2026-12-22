package com.yatharth.musitify.auth

import android.os.Build
import com.yatharth.musitify.data.repository.SettingsRepository
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * This install's identity for the server. The id is made once and kept across logouts
 * and account switches, so signing in again replaces this device's old session instead
 * of leaving a stale one in the device list.
 */
@Singleton
class DeviceIdentity @Inject constructor(
    private val settingsRepository: SettingsRepository,
) {
    suspend fun deviceId(): String =
        settingsRepository.getSettingByName(DEVICE_ID_KEY)?.value?.takeIf { it.isNotBlank() }
            ?: UUID.randomUUID().toString().also { settingsRepository.insertSetting(DEVICE_ID_KEY, it) }

    /** Shown in the device list, e.g. "Google Pixel 7". */
    fun deviceName(): String {
        val model = Build.MODEL.orEmpty()
        val maker = Build.MANUFACTURER.orEmpty()
        val name = if (model.startsWith(maker, ignoreCase = true)) model
        else "${maker.replaceFirstChar { it.uppercase() }} $model"
        return name.trim().ifEmpty { "Android" }.take(64)
    }

    companion object {
        const val DEVICE_ID_KEY = "device_id"
    }
}
