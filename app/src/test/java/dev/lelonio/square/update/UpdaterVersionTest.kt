package dev.lelonio.square.update

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdaterVersionTest {
    @Test
    fun releaseIsNewerThanItsOwnBeta() {
        assertTrue(Updater.isNewer("1.3.7", "1.3.7-beta1"))
        assertTrue(Updater.isNewer("1.3.8", "1.3.7-beta1"))
        assertFalse(Updater.isNewer("1.3.7-beta1", "1.3.7"))
        assertFalse(Updater.isNewer("1.3.6", "1.3.7-beta1"))
        assertFalse(Updater.isNewer("1.3.7", "1.3.7"))
        assertTrue(Updater.isNewer("1.10.0", "1.9.0"))
    }
}
