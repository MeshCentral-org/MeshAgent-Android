package com.meshcentral.agent

import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.text.InputFilter
import android.text.InputType
import android.widget.EditText
import android.widget.FrameLayout
import androidx.appcompat.app.AlertDialog
import androidx.preference.Preference
import androidx.preference.SwitchPreferenceCompat
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.navigation.fragment.findNavController
import androidx.preference.PreferenceFragmentCompat

// The Settings screen.
class SettingsFragment : PreferenceFragmentCompat() {

    // MARK: - Loading the Settings Screen
    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        setPreferencesFromResource(R.xml.root_preferences, rootKey)
    }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View {
        val shell = inflater.inflate(R.layout.settings_shell, container, false)
        val content = shell.findViewById<ViewGroup>(R.id.settingsContent)
        content.addView(super.onCreateView(inflater, content, savedInstanceState))
        return shell
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        setDivider(null)
        setDividerHeight(0)
        val horizontal = (20 * resources.displayMetrics.density).toInt()
        listView.setPadding(horizontal, 0, horizontal, horizontal)
        listView.clipToPadding = false
        view.findViewById<View>(R.id.settingsClose).setOnClickListener { exit() }
        settingsFragment = this
        visibleScreen = 5
        activity?.invalidateOptionsMenu()
        val owner = requireActivity() as MainActivity

        // MARK: - What Each Setting Does
        findPreference<Preference>("server_configuration")?.setOnPreferenceClickListener {
            val server = if (owner.managedConfiguration.managesServer) "Managed by organisation" else owner.getServerHost() ?: "No server configured"
            val dialog = AlertDialog.Builder(owner)
                .setTitle("Server Configuration")
                .setMessage(server)
                .setPositiveButton("Done", null)
            if (owner.canChangeServer && serverLink != null) {
                dialog.setNeutralButton("Clear Server") { _, _ -> owner.confirmServerClear() }
            }
            dialog.show()
            true
        }
        findPreference<SwitchPreferenceCompat>("pref_remote_control")?.setOnPreferenceChangeListener { _, enabled ->
            if (enabled == true && !RemoteTouchService.isEnabled(owner)) {
                owner.showRemoteTouchAccessibilitySetup()
            }
            true
        }
        findPreference<Preference>("remote_touch_accessibility")?.setOnPreferenceClickListener {
            owner.showRemoteTouchAccessibilitySetup()
            true
        }
        findPreference<Preference>("notification_settings")?.apply {
            setOnPreferenceClickListener {
                owner.openNotificationSettings()
                true
            }
        }
        findPreference<SwitchPreferenceCompat>("pref_unattended_access")?.setOnPreferenceChangeListener { preference, enabled ->
            if (enabled != true) return@setOnPreferenceChangeListener true
            // Only turn the switch on after the user accepts the explanation.
            owner.confirmUnattendedAccess {
                (preference as SwitchPreferenceCompat).isChecked = true
                for (key in listOf("pref_autoconnect", "pref_remote_control")) {
                    findPreference<SwitchPreferenceCompat>(key)?.takeIf { it.isPersistent }?.isChecked = true
                }
                refreshManagedPreferences()
            }
            false
        }
        findPreference<Preference>("unattended_setup")?.setOnPreferenceClickListener {
            owner.showUnattendedSetup()
            true
        }
        findPreference<Preference>("battery_optimization")?.setOnPreferenceClickListener {
            owner.openBatterySettings()
            true
        }
        findPreference<Preference>("samsung_sleeping_apps")?.setOnPreferenceClickListener {
            owner.openSamsungSleepingApps()
            true
        }
        findPreference<Preference>("all_files_access")?.setOnPreferenceClickListener {
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                AgentController.startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    android.net.Uri.parse("package:${owner.packageName}")))
            }
            true
        }
        findPreference<Preference>("screen_sharing_guide")?.setOnPreferenceClickListener {
            owner.showScreenSharingGuide()
            true
        }
        findPreference<Preference>("device_name")?.setOnPreferenceClickListener {
            editDeviceName(owner)
            true
        }
        findPreference<Preference>("about_app")?.setOnPreferenceClickListener {
            findNavController().navigate(R.id.action_settingsFragment_to_aboutFragment)
            true
        }
        refreshManagedPreferences()
    }

    // MARK: - Changing the Device Name
    private fun editDeviceName(owner: MainActivity) {
        if (owner.managedConfiguration.deviceName != null) return
        val field = EditText(owner).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
            filters = arrayOf(InputFilter.LengthFilter(64))
            setSingleLine()
            setText(owner.effectiveDeviceName)
            selectAll()
            contentDescription = getString(R.string.settings_device_name)
        }
        val padding = (24 * resources.displayMetrics.density).toInt()
        val content = FrameLayout(owner).apply {
            setPadding(padding, 0, padding, 0)
            addView(field, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val dialog = AlertDialog.Builder(owner)
            .setTitle(R.string.edit_device_name)
            .setMessage(R.string.edit_device_name_detail)
            .setView(content)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.save_device_name, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (owner.saveDeviceName(field.text.toString())) {
                    dialog.dismiss()
                } else {
                    field.error = getString(if (field.text.isBlank()) R.string.device_name_required else R.string.device_name_unavailable)
                }
            }
        }
        dialog.show()
    }

    // MARK: - Showing Managed Settings
    // Settings from the MDM are shown but can't be changed.
    internal fun refreshManagedPreferences() {
        val owner = activity as? MainActivity ?: return
        val config = owner.managedConfiguration
        findPreference<Preference>("device_name")?.apply {
            summary = if (config.deviceName == null) owner.effectiveDeviceName
                else getString(R.string.managed_device_name, owner.effectiveDeviceName)
            isSelectable = config.deviceName == null
        }
        findPreference<Preference>("server_configuration")?.summary =
            if (config.managesServer) "Managed by organisation" else owner.getServerHost() ?: "No server configured"
        findPreference<Preference>("managed_session_policy")?.apply {
            isVisible = config.boolean("AllowScreenSessions") != null || config.boolean("AllowFileSessions") != null
            summary = "Screen sharing: ${if (owner.allowScreenSessions) "allowed" else "blocked"} · Files: ${if (owner.allowFileSessions) "allowed" else "blocked"}"
            isSelectable = false
        }
        for ((key, restriction) in listOf("pref_autoconnect" to "AutoConnect",
                "pref_autoconsent" to "AutoAcceptSessions", "pref_launch_on_startup" to "LaunchOnStartup",
                "pref_remote_control" to "AllowRemoteControl", "pref_unattended_access" to "AllowUnattendedAccess",
                "pref_session_notification" to "ShowActiveSessions")) {
            findPreference<SwitchPreferenceCompat>(key)?.apply {
                val enforced = AgentController.enterpriseEnforced &&
                    key in listOf("pref_autoconnect", "pref_remote_control", "pref_unattended_access")
                val managed = config.boolean(restriction) ?: if (enforced) true else null
                isPersistent = managed == null
                isEnabled = managed == null
                isChecked = managed ?: config.effectiveBoolean(owner, restriction, key, key == "pref_session_notification")
            }
        }
        // With unattended access on, operators aren't asked for approval, so say that instead.
        findPreference<SwitchPreferenceCompat>("pref_remote_control")?.setSummary(
            if (AgentController.unattendedAccess) R.string.remote_touch_unattended_summary else R.string.remote_touch_summary)
        findPreference<Preference>("unattended_setup")?.apply {
            val missing = AgentController.missingUnattendedSetup().size
            isVisible = AgentController.unattendedAccess
            summary = if (missing == 0) getString(R.string.unattended_ready)
                else resources.getQuantityString(R.plurals.unattended_steps_left, missing, missing)
        }
        findPreference<Preference>("battery_optimization")?.apply {
            isVisible = AgentController.unattendedAccess
            summary = getString(if (AgentController.isIgnoringBatteryOptimizations()) R.string.battery_optimization_ready
                else R.string.battery_optimization_summary)
        }
        // Samsung hides apps from its list once battery optimization is off for them.
        findPreference<Preference>("samsung_sleeping_apps")?.isVisible = AgentController.unattendedAccess &&
            AgentController.isSamsungDevice && !AgentController.isIgnoringBatteryOptimizations()
        findPreference<Preference>("all_files_access")?.apply {
            isVisible = AgentController.allFilesAccessAvailable
            summary = getString(if (AgentController.hasAllFilesAccess()) R.string.all_files_access_ready
                else R.string.all_files_access_summary)
        }
        findPreference<Preference>("remote_touch_accessibility")?.apply {
            isVisible = android.os.Build.VERSION.SDK_INT >= 24 && config.boolean("AllowRemoteControl") != false
            summary = getString(when {
                RemoteTouchService.instance != null -> R.string.remote_touch_service_on
                RemoteTouchService.isEnabled(owner) -> R.string.remote_touch_service_connecting
                else -> R.string.remote_touch_service_off
            })
        }
    }

    // The user may have just changed something in Android's settings.
    override fun onResume() {
        super.onResume()
        refreshManagedPreferences()
    }

    // MARK: - Leaving Settings
    override fun onDestroyView() {
        if (settingsFragment === this) settingsFragment = null
        AgentController.settingsChanged()
        super.onDestroyView()
    }

    fun exit() {
        AgentController.settingsChanged()
        findNavController().popBackStack()
    }
}