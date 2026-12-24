package com.th0rgal.razrairdrop

import android.Manifest
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * Broadcasts the standard Apple Continuity AirDrop BLE wake-up advertisement
 * (Apple Company ID 0x004C, Type 0x05, Length 0x12) so nearby iPhones/iPads/Macs
 * wake their AWDL radio and respond to mDNS _airdrop._tcp.local discovery.
 */
object AirDropBleWake {
    private const val TAG = "AirDropBleWake"
    private const val APPLE_COMPANY_ID = 0x004C

    // Standard Apple AirDrop BLE wake packet (type=0x05, len=0x12, version=0x01, zeroed contact hashes)
    private val AIRDROP_WAKE_PAYLOAD = byteArrayOf(
        0x05, 0x12,
        0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
        0x01,
        0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
        0x00,
    )

    private val lock = Any()
    private var advertiser: BluetoothLeAdvertiser? = null
    private var activeCallback: AdvertiseCallback? = null
    private var activeLowPower: Boolean? = null
    private var shareActive: Boolean = false
    private var discoverableActive: Boolean = false

    fun hasPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_ADVERTISE,
            ) == PackageManager.PERMISSION_GRANTED
        }
        return true
    }

    fun setShareActive(context: Context, active: Boolean): Boolean = synchronized(lock) {
        shareActive = active
        syncLocked(context.applicationContext)
    }

    fun setDiscoverableActive(context: Context, active: Boolean): Boolean = synchronized(lock) {
        discoverableActive = active
        syncLocked(context.applicationContext)
    }

    internal fun startInternal(context: Context, lowPower: Boolean = false): Boolean = synchronized(lock) {
        startLocked(context.applicationContext, lowPower)
    }

    internal fun stopInternal() = synchronized(lock) {
        stopLocked()
    }

    fun start(context: Context, lowPower: Boolean = false): Boolean = synchronized(lock) {
        startLocked(context.applicationContext, lowPower)
    }

    fun stop() = synchronized(lock) {
        shareActive = false
        discoverableActive = false
        stopLocked()
    }

    private fun syncLocked(appContext: Context): Boolean = when {
        shareActive -> {
            AirDropWakeService.sync(appContext, active = true, lowPower = false)
            startLocked(appContext, lowPower = false)
        }
        discoverableActive -> {
            AirDropWakeService.sync(appContext, active = true, lowPower = true)
            true
        }
        else -> {
            AirDropWakeService.sync(appContext, active = false, lowPower = true)
            false
        }
    }

    private fun startLocked(appContext: Context, lowPower: Boolean): Boolean {
        if (!hasPermission(appContext)) {
            Log.w(TAG, "BLUETOOTH_ADVERTISE not granted; skipping Apple BLE wake")
            stopLocked()
            return false
        }

        val btManager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = btManager?.adapter
        if (adapter == null || !adapter.isEnabled) {
            Log.w(TAG, "Bluetooth adapter disabled; skipping Apple BLE wake")
            advertiser = null
            activeCallback = null
            activeLowPower = null
            return false
        }

        if (activeCallback != null && activeLowPower == lowPower) {
            return true
        }
        if (activeCallback != null) {
            stopLocked()
        }

        val adv = adapter.bluetoothLeAdvertiser ?: run {
            Log.w(TAG, "BLE advertising unsupported on this adapter")
            return false
        }

        val advertiseMode = if (lowPower) {
            AdvertiseSettings.ADVERTISE_MODE_BALANCED
        } else {
            AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY
        }
        val txPowerLevel = if (lowPower) {
            AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM
        } else {
            AdvertiseSettings.ADVERTISE_TX_POWER_HIGH
        }

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(advertiseMode)
            .setTxPowerLevel(txPowerLevel)
            .setConnectable(false)
            .setTimeout(0)
            .build()

        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addManufacturerData(APPLE_COMPANY_ID, AIRDROP_WAKE_PAYLOAD)
            .build()

        val modeLabel = if (lowPower) "balanced/medium" else "low-latency/high"
        val cb = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
                Log.i(TAG, "Apple AirDrop BLE wake advertising started ($modeLabel)")
            }

            override fun onStartFailure(errorCode: Int) {
                Log.w(TAG, "Apple AirDrop BLE wake advertising failed ($modeLabel): code=$errorCode")
                synchronized(lock) {
                    if (activeCallback === this) {
                        advertiser = null
                        activeCallback = null
                        activeLowPower = null
                    }
                }
            }
        }

        return runCatching {
            @Suppress("MissingPermission")
            adv.startAdvertising(settings, data, cb)
            advertiser = adv
            activeCallback = cb
            activeLowPower = lowPower
            true
        }.getOrElse { e ->
            Log.w(TAG, "Failed to start BLE wake advertising ($modeLabel)", e)
            false
        }
    }

    private fun stopLocked() {
        val adv = advertiser
        val cb = activeCallback
        advertiser = null
        activeCallback = null
        activeLowPower = null
        if (adv != null && cb != null) {
            runCatching {
                @Suppress("MissingPermission")
                adv.stopAdvertising(cb)
                Log.i(TAG, "Apple AirDrop BLE wake advertising stopped")
            }
        }
    }
}
