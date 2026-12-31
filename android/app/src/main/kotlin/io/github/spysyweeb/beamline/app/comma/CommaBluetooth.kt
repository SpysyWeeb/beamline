package io.github.spysyweeb.beamline.app.comma

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.companion.AssociationInfo
import android.companion.CompanionDeviceManager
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

    fun paired(device: BluetoothDevice): Boolean = device.bondState == BluetoothDevice.BOND_BONDED

    /** Pairs with [device]; Android shows the number on both screens and asks. False when it did not come to it. */
    suspend fun pair(device: BluetoothDevice): Boolean = changeBond(device) { device.createBond() } == BluetoothDevice.BOND_BONDED

    /** Ends the pairing with [device], the one [chosen] in Android's list (its answer). False where only the user can do that: before Android 16. */
    suspend fun unpair(device: BluetoothDevice, chosen: Intent): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.BAKLAVA) return false
        val association = IntentCompat.getParcelableExtra(chosen, CompanionDeviceManager.EXTRA_ASSOCIATION, AssociationInfo::class.java) ?: return false
        val companions = context.getSystemService(CompanionDeviceManager::class.java)
        return changeBond(device) { companions.removeBond(association.id) } == BluetoothDevice.BOND_NONE
    }

    /** Asks for a change of the pairing with [device] and waits for its end: the bond state then, or as it is when [ask] is refused. */
    private suspend fun changeBond(device: BluetoothDevice, ask: () -> Boolean): Int =
        broadcasts(BluetoothDevice.ACTION_BOND_STATE_CHANGED).transform { change ->
            if (change == null) {
                if (!ask()) emit(device.bondState)
            } else if (IntentCompat.getParcelableExtra(change, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java) == device) {
                val state = change.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_BONDING)
                if (state != BluetoothDevice.BOND_BONDING) emit(state)
            }
        }.first()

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
