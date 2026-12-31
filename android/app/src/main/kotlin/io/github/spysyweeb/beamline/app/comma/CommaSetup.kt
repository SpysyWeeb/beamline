package io.github.spysyweeb.beamline.app.comma

import android.Manifest
import android.bluetooth.BluetoothDevice
import android.companion.AssociationRequest
import android.companion.BluetoothDeviceFilter
import android.companion.CompanionDeviceManager
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageManager
import androidx.activity.ComponentActivity
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.IntentCompat
import io.github.spysyweeb.beamline.app.AppGraph
import kotlinx.coroutines.launch
import java.util.regex.Pattern

/**
 * What turning on "Send route to comma" asks of the user (docs/architecture.md section 4): the Nearby devices permission,
 * then Android's own list of the comma devices around, then the pairing. Made with the [activity]; [graph] is there
 * once the activity is created.
 */
@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION") // the chooser's calls as every Android from 8 on has them
internal class CommaSetup(private val activity: ComponentActivity, private val graph: () -> AppGraph) {
    private val askPermission = activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        graph().commaAllowed.value = granted
        if (granted) chooseFirst()
    }
    private val showChooser = activity.registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        result.data?.let(::pair)
    }

    fun turnOn() {
        graph().updateComma { it.copy(on = true) }
        if (graph().commaBluetooth.allowed()) chooseFirst() else askPermission.launch(Manifest.permission.BLUETOOTH_CONNECT)
    }

    /** The switch opens the list by itself while no comma is chosen; not while guiding, and there is nothing to list while Bluetooth is off. */
    private fun chooseFirst() {
        val g = graph()
        if (g.comma.state.value.address == null && !g.driving() && g.commaBluetooth.isOn()) choose()
    }

    /** Android's list of the devices around whose name starts with "comma". */
    fun choose() {
        if (!activity.packageManager.hasSystemFeature(PackageManager.FEATURE_COMPANION_DEVICE_SETUP)) {
            graph().flows.snackbar = CommaTexts.NO_CHOOSER
            return
        }
        val named = BluetoothDeviceFilter.Builder().setNamePattern(Pattern.compile("^comma.*")).build()
        activity.getSystemService(CompanionDeviceManager::class.java).associate(
            AssociationRequest.Builder().addDeviceFilter(named).build(),
            object : CompanionDeviceManager.Callback() {
                override fun onDeviceFound(chooser: IntentSender) = showChooser.launch(IntentSenderRequest.Builder(chooser).build())
                override fun onFailure(error: CharSequence?) { // nothing found, or the list was closed
                    graph().flows.snackbar = CommaTexts.NONE_CHOSEN
                }
            },
            null,
        )
    }

    /**
     * A comma counts as chosen once it is paired. The one [chosen] in the list is in its pairing window: one that is paired
     * already is paired anew, because it may have forgotten this phone, which the phone cannot see.
     */
    private fun pair(chosen: Intent) {
        val device = IntentCompat.getParcelableExtra(chosen, CompanionDeviceManager.EXTRA_DEVICE, BluetoothDevice::class.java) ?: return
        val g = graph()
        val bluetooth = g.commaBluetooth
        g.scope.launch {
            if (bluetooth.paired(device) && !bluetooth.unpair(device, chosen)) {
                g.flows.snackbar = CommaTexts.PAIRED_BEFORE
            } else if (!bluetooth.pair(device)) {
                g.flows.snackbar = CommaTexts.NOT_PAIRED
                g.updateComma { if (it.address == device.address) it.copy(address = null) else it }
                return@launch
            }
            g.updateComma { it.copy(address = device.address) }
        }
    }
}
