package org.example.fireflyvpn.util.crypto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom

class DeviceIdentityManagerTest {
    @Test
    fun `install id is random lowercase sha256 hex`() {
        val first = InstallIdentity.newId(SecureRandom(byteArrayOf(1, 2, 3)))
        val second = InstallIdentity.newId(SecureRandom(byteArrayOf(4, 5, 6)))

        assertNotEquals(first, second)
        assertEquals(64, first.length)
        assertTrue(InstallIdentity.isValid(first))
        assertFalse(first.any(Char::isUpperCase))
    }

    @Test
    fun `only persisted sha256 hex ids are reused`() {
        assertTrue(InstallIdentity.isValid("a".repeat(64)))
        assertFalse(InstallIdentity.isValid(null))
        assertFalse(InstallIdentity.isValid(""))
        assertFalse(InstallIdentity.isValid("A".repeat(64)))
        assertFalse(InstallIdentity.isValid("a".repeat(63)))
    }
}
