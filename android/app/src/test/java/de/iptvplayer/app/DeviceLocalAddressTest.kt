package de.iptvplayer.app

import de.iptvplayer.app.player.isDeviceLocal
import java.net.InetAddress
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceLocalAddressTest {
    private fun ip(s: String) = InetAddress.getByName(s)

    @Test
    fun blocksDeviceAndLinkLocalTargets() {
        for (a in listOf("127.0.0.1", "127.8.9.10", "0.0.0.0", "0.1.2.3", "169.254.169.254", "255.255.255.255",
            "224.0.0.1", "::1", "::", "fe80::1", "::ffff:127.0.0.1", "::7f00:1", "::a9fe:a9fe")) {
            assertTrue(a, isDeviceLocal(ip(a)))
        }
    }

    @Test
    fun allowsPublicAndHomeNetworkTargets() {
        for (a in listOf("8.8.8.8", "192.168.1.20", "10.0.0.5", "172.16.1.1", "2001:4860::8888", "fd12::1", "::808:808")) {
            assertFalse(a, isDeviceLocal(ip(a)))
        }
    }
}
