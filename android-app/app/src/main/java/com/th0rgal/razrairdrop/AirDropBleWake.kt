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

    private var advertiser: BluetoothLeAdvertiser? = null
    private var activeCallback: AdvertiseCallback? = null

    fun hasPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_ADVERTISE,
            ) == PackageManager.PERMISSION_GRANTED
        }
        return true
    }

    fun start(context: Context): Boolean {
        if (!hasPermission(context)) {
            Log.w(TAG, "BLUETOOTH_ADVERTISE not granted; skipping Apple BLE wake")
            return false
        }
        if (activeCallback != null) return true

        val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = btManager?.adapter
        if (adapter == null || !adapter.isEnabled) {
            Log.w(TAG, "Bluetooth adapter disabled; skipping Apple BLE wake")
            return false
        }
        val adv = adapter.bluetoothLeAdvertiser ?: run {
            Log.w(TAG, "BLE advertising unsupported on this adapter")
            return false
        }

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(false)
            .setTimeout(0)
            .build()

        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addManufacturerData(APPLE_COMPANY_ID, AIRDROP_WAKE_PAYLOAD)
            .build()

        val cb = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
                Log.i(TAG, "Apple AirDrop BLE wake advertising started")
            }

            override fun onStartFailure(errorCode: Int) {
                Log.w(TAG, "Apple AirDrop BLE wake advertising failed: code=$errorCode")
                activeCallback = null
            }
        }

        return runCatching {
            @Suppress("MissingPermission")
            adv.startAdvertising(settings, data, cb)
            advertiser = adv
            activeCallback = cb
            true
        }.getOrElse { e ->
            Log.w(TAG, "Failed to start BLE wake advertising", e)
            false
        }
    }

    fun stop() {
        val adv = advertiser
        val cb = activeCallback
        advertiser = null
        activeCallback = null
        if (adv != null && cb != null) {
            runCatching {
                @Suppress("MissingPermission")
                adv.stopAdvertising(cb)
            }
        }
    }
}
