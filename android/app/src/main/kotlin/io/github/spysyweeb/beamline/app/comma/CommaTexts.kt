package io.github.spysyweeb.beamline.app.comma

/** Every word of the link to a comma device that the user sees (Settings, and [ROUTE_TAKEN] on the map). */
internal object CommaTexts {
    const val SECTION = "comma device"
    const val SWITCH = "Send route to comma"

    /** The line under the switch. */
    fun line(s: CommaStatus): String = when (s) {
        CommaStatus.OFF -> "Sends your route, your position and nearby roads over Bluetooth while you drive a trip"
        CommaStatus.NOT_ALLOWED -> "Beamline is not allowed to use Nearby devices"
        CommaStatus.BLUETOOTH_OFF -> "Bluetooth is off"
        CommaStatus.NOT_CHOSEN -> "No comma chosen yet"
        CommaStatus.NOT_CONNECTED -> "Not connected. Beamline connects while it guides a trip."
        CommaStatus.CONNECTED -> "Connected"
        CommaStatus.HAS_ROUTE -> "Connected. The comma has your route."
    }

    /** Once a trip, for the few seconds of a line at the bottom of the map. */
    const val ROUTE_TAKEN = "The comma has your route"

    const val ALLOW = "Allow Nearby devices"
    const val ALLOW_TEXT = "Opens the app's settings: Permissions, Nearby devices"

    const val CHOOSE = "Choose a comma"
    const val CHOOSE_ANOTHER = "Pair again or choose another comma"
    const val CHOOSE_TEXT = "Start pairing on the comma's screen first"

    const val TURN_ON_BLUETOOTH = "Turn on Bluetooth first"
    const val NO_CHOOSER = "This phone cannot look for Bluetooth devices"
    const val NONE_CHOSEN = "Nothing chosen. Start pairing on the comma's screen and try again."
    const val PAIRED_BEFORE = "Paired before. If it does not connect, forget it in Android's Bluetooth settings and choose it again."
    const val NOT_PAIRED = "Not paired with the comma. Start pairing on its screen and try again."
}
