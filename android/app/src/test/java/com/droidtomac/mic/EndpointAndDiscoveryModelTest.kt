package com.droidtomac.mic

import com.droidtomac.mic.discovery.MacDiscoveryTracker
import com.droidtomac.mic.discovery.MdnsMacDiscovery
import com.droidtomac.mic.model.DiscoveredMac
import com.droidtomac.mic.model.EndpointValidator
import com.droidtomac.mic.model.MacEndpointResolver
import com.droidtomac.mic.model.MacSelectorDisplay
import com.droidtomac.mic.model.StreamingSnapshot
import com.droidtomac.mic.prefs.EndpointPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class EndpointAndDiscoveryModelTest {

    private fun sampleMac(
        serviceName: String = "DroidToMac-Mac",
        displayName: String = "Sungbin's MacBook Pro",
        host: String = "192.168.1.42",
        port: Int = 51234,
        macIdHex: String? = "11111111111111111111111111111111",
    ): DiscoveredMac = DiscoveredMac(
        serviceName = serviceName,
        displayName = displayName,
        host = host,
        port = port,
        macIdHex = macIdHex,
    )

    @Test
    fun parsesTxtRecordsIncludingMacIdFromProtocolSpec() {
        val attrs = mapOf(
            "v" to "1".toByteArray(),
            "id" to "AABBCCDDEEFF00112233445566778899".toByteArray(),
            "sr" to "48000".toByteArray(),
            "ch" to "1".toByteArray(),
            "frame" to "480".toByteArray(),
            "name" to "Sungbin's MacBook Pro".toByteArray(),
        )
        val mac = DiscoveredMac.fromResolvedService(
            serviceName = "DroidToMac-Mac",
            host = "192.168.1.42",
            port = 51234,
            txtAttributes = attrs,
        )
        assertEquals("Sungbin's MacBook Pro", mac.displayName)
        assertEquals("aabbccddeeff00112233445566778899", mac.macIdHex)
        assertEquals("192.168.1.42:51234", mac.endpoint)
        assertEquals(48_000, mac.sampleRate)
        assertEquals(1, mac.channels)
        assertEquals(480, mac.frameSamples)
        assertEquals(1, mac.protocolVersion)
    }

    @Test
    fun fallsBackToDefaultsWhenTxtMissingOrInvalid() {
        val attrs = mapOf(
            "id" to "not-a-valid-hex".toByteArray(),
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
        assertNull(mac.macIdHex)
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
        assertTrue(MdnsMacDiscovery.matchesServiceType("_droidtomac._udp."))
        assertTrue(MdnsMacDiscovery.matchesServiceType("_droidtomac._udp"))
        assertTrue(MdnsMacDiscovery.matchesServiceType("._droidtomac._udp"))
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
    fun autoSelectsSingleDiscoveredMacWhenTargetHostIsBlank() {
        val single = sampleMac(serviceName = "MacA", displayName = "Alpha Mac", host = "192.168.1.10", port = 52001)

        val selected = MacEndpointResolver.resolveAutoSelection(
            currentHost = "   ",
            currentPort = "",
            discoveredMacs = listOf(single),
        )

        assertEquals(single, selected)
    }

    @Test
    fun leavesTwoOrMoreUntrustedMacsUnselectedUntilUserPicks() {
        val first = sampleMac(
            serviceName = "MacA",
            displayName = "Alpha Mac",
            host = "192.168.1.10",
            port = 52001,
            macIdHex = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
        )
        val second = sampleMac(
            serviceName = "MacB",
            displayName = "Beta Mac",
            host = "192.168.1.20",
            port = 52002,
            macIdHex = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
        )

        val autoSelected = MacEndpointResolver.resolveAutoSelection(
            currentHost = "",
            currentPort = "",
            discoveredMacs = listOf(first, second),
            isTrusted = { false },
        )
        assertNull(autoSelected)

        assertTrue(
            MacEndpointResolver.shouldPromptMacSelection(
                rawHost = "",
                rawPort = "",
                isManualEndpoint = false,
                discoveredMacs = listOf(first, second),
                isTrusted = { false },
            ),
        )

        val connectTarget = MacEndpointResolver.resolveConnectTarget(
            rawHost = "",
            rawPort = "",
            currentLabel = "",
            discoveredMacs = listOf(first, second),
            isTrusted = { false },
        )
        assertNull(connectTarget)

        val selector = MacEndpointResolver.resolveSelectorDisplay(
            snapshot = StreamingSnapshot(),
            currentHost = "",
            currentPort = "",
            selectedMacLabel = "",
            currentMacIdHex = null,
            isManualEndpoint = false,
            discoveredMacs = listOf(first, second),
        )
        assertEquals(MacSelectorDisplay.SelectPrompt(count = 2), selector)
    }

    @Test
    fun autoSelectsTrustedMacEvenWhenMultipleMacsAreDiscovered() {
        val untrusted = sampleMac(
            serviceName = "MacA",
            displayName = "Office Mac",
            host = "192.168.1.10",
            port = 52001,
            macIdHex = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
        )
        val trusted = sampleMac(
            serviceName = "MacB",
            displayName = "My MacBook Pro",
            host = "192.168.1.20",
            port = 52002,
            macIdHex = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
        )
        val isTrusted: (DiscoveredMac) -> Boolean = { it.macIdHex == trusted.macIdHex }

        val selected = MacEndpointResolver.resolveAutoSelection(
            currentHost = "",
            currentPort = "",
            discoveredMacs = listOf(untrusted, trusted),
            isTrusted = isTrusted,
        )
        assertEquals(trusted, selected)

        assertFalse(
            MacEndpointResolver.shouldPromptMacSelection(
                rawHost = "",
                rawPort = "",
                isManualEndpoint = false,
                discoveredMacs = listOf(untrusted, trusted),
                isTrusted = isTrusted,
            ),
        )

        val connectTarget = MacEndpointResolver.resolveConnectTarget(
            rawHost = "",
            rawPort = "",
            currentLabel = "",
            discoveredMacs = listOf(untrusted, trusted),
            isTrusted = isTrusted,
        )
        assertNotNull(connectTarget)
        assertEquals(trusted.host, connectTarget!!.host)
        assertEquals(trusted.port, connectTarget.port)
        assertEquals(trusted.macIdHex, connectTarget.macIdHex)
        assertEquals(trusted, connectTarget.autoSelectedMac)
    }

    @Test
    fun formatsSelectorSuffixCountWhenSelectedAmongMultipleMacs() {
        val macA = sampleMac(serviceName = "MacA", displayName = "Studio Mac", host = "192.168.1.10", port = 52001)
        val macB = sampleMac(
            serviceName = "MacB",
            displayName = "Office Mac",
            host = "192.168.1.20",
            port = 52002,
            macIdHex = "22222222222222222222222222222222",
        )
        val macC = sampleMac(
            serviceName = "MacC",
            displayName = "Living Room Mac",
            host = "192.168.1.30",
            port = 52003,
            macIdHex = "33333333333333333333333333333333",
        )

        val selectorWith3 = MacEndpointResolver.resolveSelectorDisplay(
            snapshot = StreamingSnapshot(),
            currentHost = macA.host,
            currentPort = macA.port.toString(),
            selectedMacLabel = macA.displayName,
            currentMacIdHex = macA.macIdHex,
            isManualEndpoint = false,
            discoveredMacs = listOf(macA, macB, macC),
        )
        assertEquals(MacSelectorDisplay.Selected(name = "Studio Mac", otherCount = 2), selectorWith3)

        val selectorWith1 = MacEndpointResolver.resolveSelectorDisplay(
            snapshot = StreamingSnapshot(),
            currentHost = macA.host,
            currentPort = macA.port.toString(),
            selectedMacLabel = macA.displayName,
            currentMacIdHex = macA.macIdHex,
            isManualEndpoint = false,
            discoveredMacs = listOf(macA),
        )
        assertEquals(MacSelectorDisplay.Selected(name = "Studio Mac", otherCount = 0), selectorWith1)
    }

    @Test
    fun autoUpdatesPortWhenSameMacIpReAdvertisesNewEphemeralPort() {
        val restartedMac = sampleMac(
            serviceName = "DroidToMac-Mac",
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
        val first = sampleMac(
            serviceName = "MacA",
            displayName = "Alpha Mac",
            host = "192.168.1.10",
            port = 52001,
            macIdHex = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
        )
        val second = sampleMac(
            serviceName = "MacB",
            displayName = "Beta Mac",
            host = "192.168.1.20",
            port = 52099,
            macIdHex = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
        )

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
            isManualEndpoint = true,
        )

        assertNull(selected)
    }

    @Test
    fun smartConnectResolvesSingleDiscoveredMacWhenHostInputIsBlank() {
        val single = sampleMac(displayName = "Sungbin's MacBook Pro", host = "192.168.1.42", port = 55123)

        val resolved = MacEndpointResolver.resolveConnectTarget(
            rawHost = "",
            rawPort = "",
            currentLabel = "",
            discoveredMacs = listOf(single),
        )

        assertNotNull(resolved)
        assertEquals("192.168.1.42", resolved!!.host)
        assertEquals(55123, resolved.port)
        assertEquals("Sungbin's MacBook Pro", resolved.label)
        assertEquals(single.macIdHex, resolved.macIdHex)
        assertEquals(single, resolved.autoSelectedMac)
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
            isManualEndpoint = true,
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
            isManualEndpoint = true,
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

        val duringRefresh = tracker.beginRefresh(generation = 2L)
        assertEquals(listOf(macA, macB), duringRefresh)

        val macAUpdated = macA.copy(port = 59001)
        val macC = sampleMac(serviceName = "MacC", displayName = "Gamma Mac", host = "192.168.1.30", port = 52003)
        assertEquals(listOf(macAUpdated, macB), tracker.onDiscovered(macAUpdated))
        assertEquals(listOf(macAUpdated, macB, macC), tracker.onDiscovered(macC))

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

        assertNull(tracker.finishRefreshGraceWindow(generation = 2L))
        assertEquals(listOf(macA), tracker.snapshot())

        tracker.onDiscovered(macA)
        assertNull(tracker.finishRefreshGraceWindow(generation = 3L))
        assertEquals(listOf(macA), tracker.snapshot())
    }
}
