package io.github.spysyweeb.beamline.app

import io.github.spysyweeb.beamline.app.online.OsmAccountStore
import java.io.File

/**
 * The review of audit F78 (0.1.43): the outbox waits while the OSM account is not known. The account store starts
 * unread (the Keystore is not asked on the main thread) and a Keystore error keeps the sealed file for a later read;
 * meanwhile its account reads as null, and the sender would post a note marked "Post with my OSM name" anonymously,
 * which cannot be undone. So a pass goes only when the account is known: read, or no account file there ([known]);
 * [readIfUnread] reads it (again) off the main thread before a pass. Plain Kotlin.
 */
class AccountGate(private val store: OsmAccountStore, private val file: File) {
    /** Not read yet, or the last read left the file there without an account (a Keystore error). */
    @Volatile private var unread = true

    /** A pass may go: the account was read, there is none, or one is signed in. */
    fun known(): Boolean = !unread || store.account.value != null

    /** Reads the account file when it was not read yet or could not be read (on the store thread). */
    fun readIfUnread() {
        if (!unread) return
        store.load()
        unread = store.account.value == null && file.isFile
    }

    companion object {
        /** A Send the user asked for while the account cannot be read. */
        const val NOT_READ = "Could not read your OpenStreetMap sign-in just now, so nothing was sent. Try again in a moment."
    }
}
