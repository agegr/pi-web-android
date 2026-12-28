package io.github.agegr.piweb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.json.JSONObject
import org.junit.Test

/** The text is what phoneCode() in pi-web's packaging/phone-access/network.mjs writes. */
class PairingTest {
    private val code = """{"piweb":2,"id":"0123456789ab","name":"张三的 MacBook","network":"pi-web-0123456789abcdef","key":"a-secret-made-up-for-this-test","port":30141,"gate":20123,"pin":"C0mputers-own-key_1234",""" +
        """"nodes":["tcp://node.example.com:11010","udp://[2001:db8::1]:11010"],"login":"abcdefghijklmnopqrst_-"}"""

    @Test fun readsTheComputerAndItsOneTimeLogin() {
        val computer = Pairing.parse(code)!!
        assertEquals("0123456789ab", computer.id)
        assertEquals("张三的 MacBook", computer.name)
        assertEquals("http://127.0.0.1:30141", computer.origin)
        assertEquals("C0mputers-own-key_1234", computer.pin)
        assertEquals("abcdefghijklmnopqrst_-", computer.login)
        // Kept without it: the code is good once.
        assertFalse(computer.text.contains("login"))
        val kept = Pairing.parse(computer.text)!!
        assertNull(kept.login)
        assertEquals(computer.config("a", 40000, "10.177.1.2"), kept.config("a", 40000, "10.177.1.2"))
    }

    @Test fun connectsWithoutANetworkInterfaceAndOpensNothing() {
        val lines = Pairing.parse(code)!!.config("pi-web-1", 40000).lines()
        for (line in listOf("instance_name = \"pi-web-1\"", "dhcp = false", "listeners = []", "tcp_whitelist = [\"0\"]", "udp_whitelist = [\"0\"]", "no_tun = true", "bind_addr = \"127.0.0.1:40000\"", "dst_addr = \"10.177.170.1:20123\"",
            "peer = [{ uri = \"tcp://node.example.com:11010\" }, { uri = \"udp://[2001:db8::1]:11010\" }]")) assertTrue(line, line in lines)
    }

    /** The computer and the phones of the EasyTier app are in 10.177.170.0/24. */
    @Test fun picksAnAddressNobodyElseHas() {
        val computer = Pairing.parse(code)!!
        val addresses = List(2_000) { Regex("ipv4 = \"10\\.177\\.(\\d+)\\.(\\d+)/16\"").find(computer.config("a", 40000))!!.groupValues.drop(1).map(String::toInt) }
        assertTrue(addresses.all { (net, host) -> net in 0..169 && host in 1..254 })
        assertTrue(addresses.distinct().size > 1_800)
    }

    @Test fun refusesWhatPiWebDoesNotWrite() {
        fun refused(old: String, new: String) = assertNull(new, Pairing.parse(code.replace(old, new).also { check(it != code) }))
        assertNull(Pairing.parse("https://example.com"))
        assertNull(Pairing.parse("{}"))
        refused("\"piweb\":2", "\"piweb\":1")
        refused("\"pin\":\"C0mputers-own-key_1234\",", "")
        refused("30141", "80")
        refused("a-secret-made-up-for-this-test", "")
        // Nothing gets out of its place in the configuration.
        refused("a-secret-made-up-for-this-test", "a-secret-made-up\\\"\\n[flags]")
        refused("tcp://node.example.com:11010", "tcp://node:1\\\" }]\\nlisteners = [\\\"tcp://0.0.0.0:1")
        refused("0123456789ab\"", "../../0123ab\"")
    }

    /** An address typed in rather than scanned: no EasyTier, the page itself. */
    @Test fun opensAComputerByItsOwnAddress() {
        val computer = Pairing.direct("https://pi.example.com")!!
        assertEquals("https://pi.example.com", computer.url)
        assertEquals("https://pi.example.com", computer.origin)
        assertEquals("pi.example.com", computer.name)
        assertTrue(Regex("\"id\":\"[0-9a-f]{12}\"").containsMatchIn(computer.text))
        // What is kept reads back the same, and stays a direct computer.
        val kept = Pairing.parse(computer.text)!!
        assertEquals(computer.id, kept.id)
        assertEquals(computer.name, kept.name)
        assertEquals(computer.url, kept.url)
        assertEquals(computer.origin, kept.origin)
        assertNull(kept.login)
    }

    @Test fun takesAnAddressWithoutItsSchemeOrALinkToIt() {
        assertEquals("https://pi.example.com", Pairing.direct("pi.example.com")!!.url)
        assertEquals("https://pi.example.com:8443/pi", Pairing.direct("https://pi.example.com:8443/pi/")!!.url)
        assertEquals("http://192.168.1.10:30141", Pairing.direct("http://192.168.1.10:30141")!!.url)
        assertNull(Pairing.direct("not an address"))
        assertNull(Pairing.direct(""))
        assertNull(Pairing.direct("https://"))
        assertNull(Pairing.parse("""{"piweb":3,"id":"0123456789ab","name":"x","url":"ftp://example.com"}"""))
        assertNull(Pairing.parse("""{"piweb":3,"id":"0123456789ab","name":"x"}"""))
    }

    @Test fun aCodeScannedAgainReplacesItsComputer() {
        fun computer(id: String, port: Int = 30141) = Pairing.parse(code.replace("0123456789ab\"", "$id\"").replace("30141", "$port"))!!
        val list = emptyList<Pairing>().with(computer("000000000001")).with(computer("000000000002"))
        assertEquals(listOf("000000000001", "000000000002"), list.map { it.id })
        assertEquals(listOf(30200, 30141), list.with(computer("000000000001", 30200)).map { it.port })
    }

    /** Shortened from what EasyTier 2.7.2 reports. */
    @Test fun knowsHowFarAConnectionHasCome() {
        val events = """"events":["{\"event\":{\"PeerConnAdded\":{\"conn_id\":\"1\"}}}"]"""
        val node = """{"peer_id":1,"cost":1,"hostname":"PublicServer"}"""
        val phone = """{"peer_id":2,"ipv4_addr":{"address":{"addr":179392417},"network_length":16}}"""
        val computer = """{"peer_id":3,"ipv4_addr":{"address":{"addr":179415553},"network_length":24}}"""
        val peers = """"peers":[{"peer_id":1,"conns":[{"conn_id":"1"}]}]"""
        fun step(info: String) = Step.of(JSONObject("{$info}"))
        assertEquals(Step.NODE, Step.of(null))
        assertEquals(Step.NODE, step(""""running":true,$events"""))
        assertEquals(Step.COMPUTER, step("$peers,\"routes\":[$node,$phone]"))
        assertEquals(Step.ANSWER, step("$peers,\"routes\":[$node,$phone,$computer]"))
    }
}
