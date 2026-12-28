package com.meshcentral.agent

import android.content.Context
import android.content.RestrictionsManager
import android.os.Bundle
import androidx.preference.PreferenceManager

// Settings pushed to the device by an MDM.
internal class ManagedConfiguration(private val values: Bundle = Bundle.EMPTY) {
    // MARK: - Server and Device Name
    val managesServer get() = values.containsKey("ConnectionString")
    val serverLink get() = values.getString("ConnectionString")?.trim()
    val deviceName get() = values.getString("DeviceName")?.trim()?.takeIf { it.isNotEmpty() }?.take(64)

    // MARK: - On and Off Settings
    @Suppress("DEPRECATION")
    fun boolean(key: String): Boolean? = values.get(key) as? Boolean

    // Use the MDM setting first, then the one saved on this device.
    fun effectiveBoolean(context: Context, key: String, preference: String, default: Boolean): Boolean =
        boolean(key) ?: PreferenceManager.getDefaultSharedPreferences(context).getBoolean(preference, default)

    // MARK: - Reading the Settings
    companion object {
        fun read(context: Context): ManagedConfiguration {
            val manager = context.getSystemService(Context.RESTRICTIONS_SERVICE) as? RestrictionsManager
            return ManagedConfiguration(manager?.applicationRestrictions ?: Bundle.EMPTY)
        }
    }
}
