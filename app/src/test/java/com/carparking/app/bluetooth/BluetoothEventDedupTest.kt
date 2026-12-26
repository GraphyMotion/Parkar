package com.carparking.app.bluetooth

import com.carparking.app.bluetooth.BluetoothPreferences.encodeEvent
import com.carparking.app.bluetooth.BluetoothPreferences.isDuplicateEvent
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BluetoothEventDedupTest {
    private val t = 1_000_000L
    private val lastDisconnect = encodeEvent(connected = false, timestamp = t)

    @Test fun `meme evenement dans la fenetre est un doublon`() =
        assertTrue(isDuplicateEvent(lastDisconnect, connected = false, now = t + 5_000))

    @Test fun `apres la fenetre ce n'est plus un doublon`() =
        assertFalse(isDuplicateEvent(lastDisconnect, connected = false, now = t + 15_000))

    @Test fun `une reconnexion rapide n'est pas un doublon`() =
        assertFalse(isDuplicateEvent(lastDisconnect, connected = true, now = t + 1_000))

    @Test fun `premier evenement ou horloge reculee`() {
        assertFalse(isDuplicateEvent(null, connected = false, now = t))
        assertFalse(isDuplicateEvent(lastDisconnect, connected = false, now = t - 60_000))
    }
}
