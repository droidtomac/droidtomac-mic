package com.droidmic.android

import com.droidmic.android.discovery.MacDiscoveryTracker
import com.droidmic.android.discovery.MdnsMacDiscovery
import com.droidmic.android.model.DiscoveredMac
import com.droidmic.android.model.EndpointValidator
import com.droidmic.android.model.MacEndpointResolver
import com.droidmic.android.prefs.EndpointPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class EndpointAndDiscoveryModelTest {

    private fun sampleMac(
        serviceName: String = "DroidMic-Mac",
        displayName: String = "Sungbin's MacBook Pro",
        host: String = "192.168.1.42",
        port: Int = 51234,
    ): DiscoveredMac = DiscoveredMac(
        serviceName = serviceName,
        displayName = displayName,
        host = host,
        port = port,
    )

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

    @Test
    fun autoSelectsFirstDiscoveredMacWhenTargetHostIsBlank() {
        val first = sampleMac(serviceName = "MacA", displayName = "Alpha Mac", host = "192.168.1.10", port = 52001)
        val second = sampleMac(serviceName = "MacB", displayName = "Beta Mac", host = "192.168.1.20", port = 52002)

        val selected = MacEndpointResolver.resolveAutoSelection(
            currentHost = "   ",
            currentPort = "",
            discoveredMacs = listOf(first, second),
        )

        assertEquals(first, selected)
    }

    @Test
    fun autoUpdatesPortWhenSameMacIpReAdvertisesNewEphemeralPort() {
        val restartedMac = sampleMac(
            serviceName = "DroidMic-Mac",
            displayName = "Sungbin's MacBook Pro",
            host = "192.168.1.42",
            port = 61234,
        )

        val selected = MacEndpointResolver.resolveAutoSelection(
            currentHost = "192.168.1.42",
            currentPort = "51234",
            discoveredMacs = listOf(restartedMac),
        )

        assertEquals(restartedMac, selected)
        assertEquals(61234, selected?.port)
    }

    @Test
    fun preservesSelectionOfSecondDiscoveredMacWhenListUpdates() {
        val first = sampleMac(serviceName = "MacA", displayName = "Alpha Mac", host = "192.168.1.10", port = 52001)
        val second = sampleMac(serviceName = "MacB", displayName = "Beta Mac", host = "192.168.1.20", port = 52099)

        val selected = MacEndpointResolver.resolveAutoSelection(
            currentHost = "192.168.1.20",
            currentPort = "52002",
            discoveredMacs = listOf(first, second),
        )

        assertEquals(second, selected)
    }

    @Test
    fun doesNotOverwriteManuallyEnteredDifferentHostIp() {
        val discovered = sampleMac(host = "192.168.1.42", port = 51234)

        val selected = MacEndpointResolver.resolveAutoSelection(
            currentHost = "192.168.1.99",
            currentPort = "50000",
            discoveredMacs = listOf(discovered),
        )

        assertNull(selected)
    }

    @Test
    fun smartConnectResolvesFirstDiscoveredMacWhenHostInputIsBlank() {
        val first = sampleMac(displayName = "Sungbin's MacBook Pro", host = "192.168.1.42", port = 55123)
        val second = sampleMac(serviceName = "Other", displayName = "Studio Mac", host = "192.168.1.88", port = 55124)

        val resolved = MacEndpointResolver.resolveConnectTarget(
            rawHost = "",
            rawPort = "",
            currentLabel = "",
            discoveredMacs = listOf(first, second),
        )

        assertNotNull(resolved)
        assertEquals("192.168.1.42", resolved!!.host)
        assertEquals(55123, resolved.port)
        assertEquals("Sungbin's MacBook Pro", resolved.label)
        assertEquals(first, resolved.autoSelectedMac)
    }

    @Test
    fun smartConnectFailsWhenHostIsBlankAndNoMacsDiscovered() {
        val resolved = MacEndpointResolver.resolveConnectTarget(
            rawHost = "",
            rawPort = "",
            currentLabel = "",
            discoveredMacs = emptyList(),
        )

        assertNull(resolved)
    }

    @Test
    fun smartConnectRespectsManualHostAndRejectsInvalidExplicitPort() {
        val discovered = sampleMac(host = "192.168.1.42", port = 55123)

        val manual = MacEndpointResolver.resolveConnectTarget(
            rawHost = "10.0.0.5",
            rawPort = "50100",
            currentLabel = "",
            discoveredMacs = listOf(discovered),
        )
        assertNotNull(manual)
        assertEquals("10.0.0.5", manual!!.host)
        assertEquals(50100, manual.port)
        assertEquals("", manual.label)
        assertNull(manual.autoSelectedMac)

        val invalidPort = MacEndpointResolver.resolveConnectTarget(
            rawHost = "192.168.1.42",
            rawPort = "99999",
            currentLabel = "",
            discoveredMacs = listOf(discovered),
        )
        assertNull(invalidPort)
    }

    @Test
    fun normalizesLegacyDefaultPortWhenNoHostSaved() {
        val fresh = EndpointPreferences.normalizeLoadedEndpoint("", "")
        assertEquals("", fresh.host)
        assertEquals("", fresh.port)

        val migrated = EndpointPreferences.normalizeLoadedEndpoint("", "48000")
        assertEquals("", migrated.host)
        assertEquals("", migrated.port)

        val explicitManual = EndpointPreferences.normalizeLoadedEndpoint("192.168.1.10", "48000")
        assertEquals("192.168.1.10", explicitManual.host)
        assertEquals("48000", explicitManual.port)
    }

    @Test
    fun refreshPreservesExistingMacsImmediatelyAndMergesUpdatesWithoutClearing() {
        val tracker = MacDiscoveryTracker()
        val macA = sampleMac(serviceName = "MacA", displayName = "Alpha Mac", host = "192.168.1.10", port = 52001)
        val macB = sampleMac(serviceName = "MacB", displayName = "Beta Mac", host = "192.168.1.20", port = 52002)

        tracker.onDiscovered(macA)
        tracker.onDiscovered(macB)
        assertEquals(listOf(macA, macB), tracker.snapshot())

        // Refresh must NOT emit an empty list or clear existing Macs immediately.
        val duringRefresh = tracker.beginRefresh(generation = 2L)
        assertEquals(listOf(macA, macB), duringRefresh)

        // MacA re-announces with a new port; MacC is newly discovered; MacB stays visible during grace window.
        val macAUpdated = macA.copy(port = 59001)
        val macC = sampleMac(serviceName = "MacC", displayName = "Gamma Mac", host = "192.168.1.30", port = 52003)
        assertEquals(listOf(macAUpdated, macB), tracker.onDiscovered(macAUpdated))
        assertEquals(listOf(macAUpdated, macB, macC), tracker.onDiscovered(macC))

        // After the grace window expires, only MacB (never re-seen) is pruned.
        val afterGrace = tracker.finishRefreshGraceWindow(generation = 2L)
        assertEquals(listOf(macAUpdated, macC), afterGrace)
        assertEquals(listOf(macAUpdated, macC), tracker.snapshot())
    }

    @Test
    fun supersededRefreshGraceWindowDoesNotPruneActiveMacs() {
        val tracker = MacDiscoveryTracker()
        val macA = sampleMac(serviceName = "MacA", displayName = "Alpha Mac", host = "192.168.1.10", port = 52001)
        tracker.onDiscovered(macA)

        tracker.beginRefresh(generation = 2L)
        tracker.beginRefresh(generation = 3L)

        // Stale timer callback for generation 2 must be ignored.
        assertNull(tracker.finishRefreshGraceWindow(generation = 2L))
        assertEquals(listOf(macA), tracker.snapshot())

        // Re-seeing MacA in generation 3 keeps it after generation 3 grace window finishes (returns null = no change).
        tracker.onDiscovered(macA)
        assertNull(tracker.finishRefreshGraceWindow(generation = 3L))
        assertEquals(listOf(macA), tracker.snapshot())
    }
}
