package com.droidmic.android

import com.droidmic.android.discovery.MdnsMacDiscovery
import com.droidmic.android.model.DiscoveredMac
import com.droidmic.android.model.EndpointValidator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class EndpointAndDiscoveryModelTest {

    @Test
    fun parsesTxtRecordsFromProtocolSpec() {
        val attrs = mapOf(
            "v" to "1".toByteArray(),
            "sr" to "48000".toByteArray(),
            "ch" to "1".toByteArray(),
            "frame" to "480".toByteArray(),
            "name" to "Sungbin's MacBook Pro".toByteArray(),
        )
        val mac = DiscoveredMac.fromResolvedService(
            serviceName = "DroidMic-Mac",
            host = "192.168.1.42",
            port = 51234,
            txtAttributes = attrs,
        )
        assertEquals("Sungbin's MacBook Pro", mac.displayName)
        assertEquals("192.168.1.42:51234", mac.endpoint)
        assertEquals(48_000, mac.sampleRate)
        assertEquals(1, mac.channels)
        assertEquals(480, mac.frameSamples)
        assertEquals(1, mac.protocolVersion)
    }

    @Test
    fun fallsBackToDefaultsWhenTxtMissingOrInvalid() {
        val attrs = mapOf(
            "sr" to "not-a-number".toByteArray(),
            "ch" to "99".toByteArray(),
            "frame" to "9999".toByteArray(),
        )
        val mac = DiscoveredMac.fromResolvedService(
            serviceName = "Studio Mac",
            host = "10.0.0.8",
            port = 48000,
            txtAttributes = attrs,
        )
        assertEquals("Studio Mac", mac.displayName)
        assertEquals(48_000, mac.sampleRate)
        assertEquals(1, mac.channels)
        assertEquals(480, mac.frameSamples)
    }

    @Test
    fun prefersNonLoopbackIpv4HostAddress() {
        val ipv6 = InetAddress.getByName("fe80::1")
        val loopback = InetAddress.getByName("127.0.0.1")
        val lanIpv4 = InetAddress.getByName("192.168.0.25")
        val chosen = DiscoveredMac.selectPreferredHost(listOf(ipv6, loopback, lanIpv4))
        assertEquals("192.168.0.25", chosen)
    }

    @Test
    fun validatesManualHostAndPortBounds() {
        assertTrue(EndpointValidator.isValid("192.168.1.10", EndpointValidator.parsePort("48000")))
        assertTrue(EndpointValidator.isValid("macbook.local", EndpointValidator.parsePort("1")))
        assertTrue(EndpointValidator.isValid("10.0.0.2", EndpointValidator.parsePort("65535")))
        assertFalse(EndpointValidator.isValid("", EndpointValidator.parsePort("48000")))
        assertFalse(EndpointValidator.isValid("192.168.1.10", EndpointValidator.parsePort("0")))
        assertFalse(EndpointValidator.isValid("192.168.1.10", EndpointValidator.parsePort("65536")))
        assertFalse(EndpointValidator.isValid("bad host", EndpointValidator.parsePort("48000")))
    }

    @Test
    fun matchesMdnsServiceTypeWithOrWithoutLeadingOrTrailingDot() {
        assertTrue(MdnsMacDiscovery.matchesServiceType("_droidmic._udp."))
        assertTrue(MdnsMacDiscovery.matchesServiceType("_droidmic._udp"))
        assertTrue(MdnsMacDiscovery.matchesServiceType("._droidmic._udp"))
        assertFalse(MdnsMacDiscovery.matchesServiceType("_http._tcp."))
        assertFalse(MdnsMacDiscovery.matchesServiceType(null))
    }

    @Test
    fun convertsLinearRmsToDbfs() {
        assertNull(EndpointValidator.linearToDbfs(0f))
        assertEquals(0f, EndpointValidator.linearToDbfs(1f)!!, 0.01f)
        assertEquals(-6.02f, EndpointValidator.linearToDbfs(0.5f)!!, 0.1f)
    }
}
