package io.github.spysyweeb.beamline.app.comma

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transform
import java.io.IOException
import java.util.UUID

/** The phone's Bluetooth as the link to the comma uses it. It never turns it on and never looks for devices (CommaSetup lets Android do that). */
@SuppressLint("MissingPermission") // used only while [allowed]; without the permission Android throws, and the link says "not connected"
internal class CommaBluetooth(private val context: Context) {
    private val adapter: BluetoothAdapter? get() = context.getSystemService(BluetoothManager::class.java)?.adapter

    /** "Nearby devices" is allowed (Android 12 and later ask for it). */
    fun allowed(): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    fun isOn(): Boolean = adapter?.isEnabled == true

    /** [isOn], now and after every change while collected. */
    val on: Flow<Boolean> = broadcasts(BluetoothAdapter.ACTION_STATE_CHANGED).map { isOn() }

    /** A connection to the paired device at [address], not open yet. An unpaired one is refused: no pairing question during a drive. */
    fun socket(address: String): CommaSocket {
        val device = adapter?.getRemoteDevice(address)?.takeIf { it.bondState == BluetoothDevice.BOND_BONDED } ?: throw IOException("not paired")
        val socket = device.createRfcommSocketToServiceRecord(SERVICE)
        return object : CommaSocket {
            override fun connect() = socket.connect()
            override val input get() = socket.inputStream
            override val output get() = socket.outputStream
            override fun close() = socket.close()
        }
    }

    /** Pairs with [device] unless it is paired; Android shows the number on both screens and asks. False when it did not come to it. */
    suspend fun pair(device: BluetoothDevice): Boolean {
        if (device.bondState == BluetoothDevice.BOND_BONDED) return true
        return broadcasts(BluetoothDevice.ACTION_BOND_STATE_CHANGED).transform { change ->
            if (change == null) {
                if (!device.createBond()) emit(false)
            } else if (IntentCompat.getParcelableExtra(change, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java) == device) {
                when (change.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_BONDING)) {
                    BluetoothDevice.BOND_BONDED -> emit(true)
                    BluetoothDevice.BOND_NONE -> emit(false)
                }
            }
        }.first()
    }

    /** Null once the receiver is there, then each broadcast of [action] while collected. Only the system can send these. */
    private fun broadcasts(action: String): Flow<Intent?> = callbackFlow {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                trySend(intent)
            }
        }
        ContextCompat.registerReceiver(context, receiver, IntentFilter(action), ContextCompat.RECEIVER_EXPORTED)
        trySend(null)
        awaitClose { context.unregisterReceiver(receiver) }
    }

    private companion object {
        /** The comma registers this service (docs/comma-link.md). */
        val SERVICE: UUID = UUID.fromString("c18fc18c-03da-4acc-864a-5fe75c3e3313")
    }
}
