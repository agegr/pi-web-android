package io.github.agegr.piweb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** The text is what pi-web's packaging/phone-access writes. */
class PairingTest {
    private val config = """
        instance_name = "pi-web"
        hostname = "phone"
        dhcp = true
        listeners = []
        tcp_whitelist = ["0"]
        udp_whitelist = ["0"]

        [network_identity]
        network_name = "pi-web-0123456789abcdef"
        network_secret = "a-secret-made-up-for-this-test"

        [[peer]]
        uri = "tcp://node.example.com:11010"

        [[port_forward]]
        proto = "tcp"
        bind_addr = "127.0.0.1:30141"
        dst_addr = "10.177.170.1:30141"

        [flags]
        no_tun = true
    """.trimIndent()

    @Test fun readsTheConfigurationAndTheOneTimeLogin() {
        val pairing = Pairing.parse("# pi-web-login = 50123 abcdefghijklmnopqrst_-\n$config\n")!!
        assertEquals("http://127.0.0.1:30141", pairing.origin)
        assertEquals(50123, pairing.login!!.port)
        assertEquals("abcdefghijklmnopqrst_-", pairing.login!!.code)
        // Stored without it: the code is good once.
        assertFalse(pairing.config.contains("pi-web-login"))
        assertNull(Pairing.parse(pairing.config)!!.login)
    }

    @Test fun readsWindowsLineEnds() = assertNotNull(Pairing.parse(config.replace("\n", "\r\n")))

    @Test fun refusesWhatPiWebDoesNotWrite() {
        assertNull(Pairing.parse("https://example.com"))
        assertNull("a network interface", Pairing.parse(config.replace("no_tun = true", "no_tun = false")))
        assertNull("open to the network", Pairing.parse(config.replace("127.0.0.1:30141", "0.0.0.0:30141")))
        assertNull("a second forward", Pairing.parse("$config\n[[port_forward]]\nbind_addr = \"127.0.0.1:8080\""))
        assertNull("a listener", Pairing.parse(config.replace("listeners = []", "listeners = [\"tcp://0.0.0.0:11010\"]")))
        assertNull("no secret", Pairing.parse(config.replace(Regex("network_secret = .*"), "network_secret = \"\"")))
    }
}
