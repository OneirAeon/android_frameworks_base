/*
 * Copyright (C) 2025-2026 AxionOS
 * Copyright (C) 2026 OneirAeon
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.systemui.routines.domain

import android.app.UiModeManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.hardware.display.ColorDisplayManager
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import android.nfc.NfcAdapter
import android.os.UserHandle
import android.provider.Settings
import android.util.Log
import com.android.systemui.broadcast.BroadcastDispatcher
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Application
import com.android.systemui.dagger.qualifiers.Main
import com.android.systemui.statusbar.connectivity.NetworkController
import com.android.systemui.statusbar.policy.BatteryController
import com.android.systemui.statusbar.policy.BluetoothController
import com.android.systemui.statusbar.policy.DataSaverController
import com.android.systemui.statusbar.policy.FlashlightController
import com.android.systemui.statusbar.policy.HotspotController
import com.android.systemui.statusbar.policy.LocationController
import com.android.systemui.statusbar.policy.RotationLockController
import com.android.systemui.statusbar.policy.ZenModeController
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executor
import javax.inject.Inject

/**
 * Android 14 SystemUI bridge providing system feature queries, toggles, and state callbacks
 * for Routines without requiring AxionPlatform services.
 */
@SysUISingleton
class RoutineFeatureController @Inject constructor(
    @Application private val context: Context,
    private val broadcastDispatcher: BroadcastDispatcher,
    private val networkController: NetworkController,
    private val bluetoothController: BluetoothController,
    private val hotspotController: HotspotController,
    private val flashlightController: FlashlightController,
    private val locationController: LocationController,
    private val rotationLockController: RotationLockController,
    private val batteryController: BatteryController,
    private val zenModeController: ZenModeController,
    private val dataSaverController: DataSaverController,
    private val connectivityManager: ConnectivityManager,
    @Main private val mainExecutor: Executor,
) {

    fun interface StateListener {
        fun onFeatureStateChanged(feature: String, active: Boolean)
    }

    private val listeners = CopyOnWriteArraySet<StateListener>()
    private var observing = false

    private val bluetoothCallback = object : BluetoothController.Callback {
        override fun onBluetoothStateChange(enabled: Boolean) {
            notifyListeners(FEATURE_BLUETOOTH, enabled)
        }

        override fun onBluetoothDevicesChanged() = Unit
    }

    private val hotspotCallback = HotspotController.Callback { enabled, _ ->
        notifyListeners(FEATURE_HOTSPOT, enabled)
    }

    private val flashlightCallback = object : FlashlightController.FlashlightListener {
        override fun onFlashlightChanged(enabled: Boolean) {
            notifyListeners(FEATURE_FLASHLIGHT, enabled)
        }

        override fun onFlashlightError() = Unit
        override fun onFlashlightAvailabilityChanged(available: Boolean) = Unit
    }

    private val locationCallback = object : LocationController.LocationChangeCallback {
        override fun onLocationSettingsChanged(locationEnabled: Boolean) {
            notifyListeners(FEATURE_LOCATION, locationEnabled)
        }
    }

    private val rotationCallback =
        RotationLockController.RotationLockControllerCallback { rotationLocked, _ ->
            notifyListeners(FEATURE_AUTO_ROTATE, !rotationLocked)
        }

    private val batteryCallback = object : BatteryController.BatteryStateChangeCallback {
        override fun onPowerSaveChanged(isPowerSave: Boolean) {
            notifyListeners(FEATURE_BATTERY_SAVER, isPowerSave)
        }
    }

    private val zenCallback = object : ZenModeController.Callback {
        override fun onZenChanged(zen: Int) {
            notifyListeners(FEATURE_DO_NOT_DISTURB, zen != Settings.Global.ZEN_MODE_OFF)
        }
    }

    private val dataSaverCallback = DataSaverController.Listener { isDataSaving ->
        notifyListeners(FEATURE_DATA_SAVER, isDataSaving)
    }

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            when (intent.action) {
                WifiManager.WIFI_STATE_CHANGED_ACTION -> {
                    val state = intent.getIntExtra(
                        WifiManager.EXTRA_WIFI_STATE,
                        WifiManager.WIFI_STATE_UNKNOWN,
                    )
                    if (state == WifiManager.WIFI_STATE_ENABLED) {
                        notifyListeners(FEATURE_WIFI, true)
                    } else if (state == WifiManager.WIFI_STATE_DISABLED) {
                        notifyListeners(FEATURE_WIFI, false)
                    }
                }
                Intent.ACTION_AIRPLANE_MODE_CHANGED -> {
                    val enabled = intent.getBooleanExtra("state", false)
                    notifyListeners(FEATURE_AIRPLANE_MODE, enabled)
                }
                NfcAdapter.ACTION_ADAPTER_STATE_CHANGED -> {
                    val state = intent.getIntExtra(
                        NfcAdapter.EXTRA_ADAPTER_STATE,
                        NfcAdapter.STATE_OFF,
                    )
                    if (state == NfcAdapter.STATE_ON) {
                        notifyListeners(FEATURE_NFC, true)
                    } else if (state == NfcAdapter.STATE_OFF) {
                        notifyListeners(FEATURE_NFC, false)
                    }
                }
            }
        }
    }

    fun addListener(listener: StateListener) {
        listeners.add(listener)
        if (!observing && listeners.isNotEmpty()) {
            startObserving()
        }
    }

    fun removeListener(listener: StateListener) {
        listeners.remove(listener)
        if (observing && listeners.isEmpty()) {
            stopObserving()
        }
    }

    private fun startObserving() {
        observing = true
        bluetoothController.addCallback(bluetoothCallback)
        hotspotController.addCallback(hotspotCallback)
        flashlightController.addCallback(flashlightCallback)
        locationController.addCallback(locationCallback)
        rotationLockController.addCallback(rotationCallback)
        batteryController.addCallback(batteryCallback)
        zenModeController.addCallback(zenCallback)
        dataSaverController.addCallback(dataSaverCallback)
        broadcastDispatcher.registerReceiver(
            receiver = stateReceiver,
            filter = IntentFilter().apply {
                addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
                addAction(Intent.ACTION_AIRPLANE_MODE_CHANGED)
                addAction(NfcAdapter.ACTION_ADAPTER_STATE_CHANGED)
            },
        )
    }

    private fun stopObserving() {
        observing = false
        bluetoothController.removeCallback(bluetoothCallback)
        hotspotController.removeCallback(hotspotCallback)
        flashlightController.removeCallback(flashlightCallback)
        locationController.removeCallback(locationCallback)
        rotationLockController.removeCallback(rotationCallback)
        batteryController.removeCallback(batteryCallback)
        zenModeController.removeCallback(zenCallback)
        dataSaverController.removeCallback(dataSaverCallback)
        broadcastDispatcher.unregisterReceiver(stateReceiver)
    }

    private fun notifyListeners(feature: String, active: Boolean) {
        mainExecutor.execute {
            listeners.forEach { listener ->
                runCatching { listener.onFeatureStateChanged(feature, active) }
            }
        }
    }

    fun isActive(rawFeature: String): Boolean = when (resolveFeature(rawFeature)) {
        FEATURE_WIFI -> {
            val wm = context.getSystemService(WifiManager::class.java)
            wm?.isWifiEnabled == true
        }
        FEATURE_BLUETOOTH -> bluetoothController.isBluetoothEnabled
        FEATURE_MOBILE_DATA -> networkController.mobileDataController?.isMobileDataEnabled == true
        FEATURE_AIRPLANE_MODE -> Settings.Global.getInt(
            context.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0,
        ) != 0
        FEATURE_DO_NOT_DISTURB -> zenModeController.zen != Settings.Global.ZEN_MODE_OFF
        FEATURE_DARK_MODE -> (context.resources.configuration.uiMode and
            Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        FEATURE_AUTO_ROTATE -> !rotationLockController.isRotationLocked
        FEATURE_BATTERY_SAVER -> batteryController.isPowerSave
        FEATURE_DATA_SAVER -> dataSaverController.isDataSaverEnabled
        FEATURE_HOTSPOT -> hotspotController.isHotspotEnabled
        FEATURE_LOCATION -> locationController.isLocationEnabled
        FEATURE_NFC -> runCatching {
            NfcAdapter.getDefaultAdapter(context)?.isEnabled == true
        }.getOrDefault(false)
        FEATURE_FLASHLIGHT -> flashlightController.isEnabled
        FEATURE_READING_MODE -> runCatching {
            context.getSystemService(ColorDisplayManager::class.java)
                ?.isNightDisplayActivated == true
        }.getOrDefault(false)
        FEATURE_AMBIENT_DISPLAY -> Settings.Secure.getIntForUser(
            context.contentResolver, Settings.Secure.DOZE_ALWAYS_ON, 0, UserHandle.USER_CURRENT,
        ) != 0
        FEATURE_HEADS_UP -> Settings.Global.getInt(
            context.contentResolver, Settings.Global.HEADS_UP_NOTIFICATIONS_ENABLED, 1,
        ) != 0
        else -> false
    }

    fun toggle(rawFeature: String) {
        val feature = resolveFeature(rawFeature)
        setEnabled(feature, !isActive(feature))
    }

    fun setEnabled(rawFeature: String, enabled: Boolean) {
        val feature = resolveFeature(rawFeature)
        runCatching {
            when (feature) {
                FEATURE_WIFI -> networkController.setWifiEnabled(enabled)
                FEATURE_BLUETOOTH -> bluetoothController.setBluetoothEnabled(enabled)
                FEATURE_MOBILE_DATA ->
                    networkController.mobileDataController?.setMobileDataEnabled(enabled)
                FEATURE_AIRPLANE_MODE -> connectivityManager.setAirplaneMode(enabled)
                FEATURE_DO_NOT_DISTURB -> {
                    val mode = if (enabled) {
                        Settings.Global.ZEN_MODE_IMPORTANT_INTERRUPTIONS
                    } else {
                        Settings.Global.ZEN_MODE_OFF
                    }
                    zenModeController.setZen(mode, null, TAG)
                }
                FEATURE_DARK_MODE -> {
                    val uiMode = context.getSystemService(UiModeManager::class.java)
                    uiMode?.setNightModeActivated(enabled)
                }
                FEATURE_AUTO_ROTATE -> rotationLockController.setRotationLocked(!enabled, TAG)
                FEATURE_BATTERY_SAVER -> batteryController.setPowerSaveMode(enabled)
                FEATURE_DATA_SAVER -> dataSaverController.setDataSaverEnabled(enabled)
                FEATURE_HOTSPOT -> hotspotController.setHotspotEnabled(enabled)
                FEATURE_LOCATION -> locationController.setLocationEnabled(enabled)
                FEATURE_NFC -> {
                    val adapter = NfcAdapter.getDefaultAdapter(context)
                    if (enabled) adapter?.enable() else adapter?.disable()
                }
                FEATURE_FLASHLIGHT -> flashlightController.setFlashlight(enabled)
                FEATURE_READING_MODE -> {
                    context.getSystemService(ColorDisplayManager::class.java)
                        ?.setNightDisplayActivated(enabled)
                }
                FEATURE_AMBIENT_DISPLAY -> {
                    Settings.Secure.putIntForUser(
                        context.contentResolver,
                        Settings.Secure.DOZE_ALWAYS_ON,
                        if (enabled) 1 else 0,
                        UserHandle.USER_CURRENT,
                    )
                }
                FEATURE_HEADS_UP -> {
                    Settings.Global.putInt(
                        context.contentResolver,
                        Settings.Global.HEADS_UP_NOTIFICATIONS_ENABLED,
                        if (enabled) 1 else 0,
                    )
                }
                else -> Log.w(TAG, "Unsupported routine feature: $rawFeature")
            }
        }.onFailure { e ->
            Log.e(TAG, "Failed to set feature $feature=$enabled", e)
        }
    }

    companion object {
        private const val TAG = "RoutineFeatureController"

        const val FEATURE_WIFI = "wifi"
        const val FEATURE_BLUETOOTH = "bluetooth"
        const val FEATURE_MOBILE_DATA = "mobile_data"
        const val FEATURE_AIRPLANE_MODE = "airplane_mode"
        const val FEATURE_DO_NOT_DISTURB = "do_not_disturb"
        const val FEATURE_DARK_MODE = "dark_mode"
        const val FEATURE_AUTO_ROTATE = "auto_rotate"
        const val FEATURE_BATTERY_SAVER = "battery_saver"
        const val FEATURE_DATA_SAVER = "data_saver"
        const val FEATURE_HOTSPOT = "hotspot"
        const val FEATURE_LOCATION = "location"
        const val FEATURE_NFC = "nfc"
        const val FEATURE_FLASHLIGHT = "flashlight"
        const val FEATURE_READING_MODE = "reading_mode"
        const val FEATURE_AMBIENT_DISPLAY = "ambient_display"
        const val FEATURE_HEADS_UP = "heads_up"

        private val ALIASES = mapOf(
            "zen" to FEATURE_DO_NOT_DISTURB,
            "dnd" to FEATURE_DO_NOT_DISTURB,
            "rotation" to FEATURE_AUTO_ROTATE,
            "night_light" to FEATURE_READING_MODE,
            "aod" to FEATURE_AMBIENT_DISPLAY,
        )

        fun resolveFeature(name: String): String =
            ALIASES[name.lowercase()] ?: name.lowercase()
    }
}
