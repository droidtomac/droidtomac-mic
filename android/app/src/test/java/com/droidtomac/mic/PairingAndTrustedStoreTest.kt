package com.droidtomac.mic

import com.droidtomac.mic.model.ConnectionState
import com.droidtomac.mic.model.PinInputHelper
import com.droidtomac.mic.model.StreamingError
import com.droidtomac.mic.nativebridge.NativeContract
import com.droidtomac.mic.nativebridge.SenderBridge
import com.droidtomac.mic.prefs.TrustedMac
import com.droidtomac.mic.prefs.TrustedMacRepository
import com.droidtomac.mic.prefs.TrustedMacStoreCodec
import com.droidtomac.mic.service.NotificationPersistencePolicy
import com.droidtomac.mic.service.PairingHandshakeRunner
import com.droidtomac.mic.service.PairingOutcome
import com.droidtomac.mic.service.PairingProgressListener
import com.droidtomac.mic.service.StreamingNotificationMode
import com.droidtomac.mic.service.StreamingNotificationPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

class PairingAndTrustedStoreTest {

    private class InMemoryTrustedMacRepo(
        private val clientId: String = "0123456789abcdef0123456789abcdef",
    ) : TrustedMacRepository {
        val store = LinkedHashMap<String, TrustedMac>()

        override fun getOrCreateClientIdHex(): String = clientId

        override fun getTokenFor(macIdHex: String?, host: String): String =
            TrustedMacStoreCodec.findTrustedMac(store, macIdHex, host)?.authTokenHex.orEmpty()

        override fun saveTrustedMac(
            macIdHex: String,
            authTokenHex: String,
            displayName: String,
            host: String,
        ) {
            val id = TrustedMacStoreCodec.normalizeNonZeroHex32(macIdHex) ?: return
            val token = TrustedMacStoreCodec.normalizeNonZeroHex32(authTokenHex) ?: return
            store[id] = TrustedMac(id, token, displayName, host)
        }

        override fun isTrustedMac(macIdHex: String?, host: String): Boolean =
            TrustedMacStoreCodec.findTrustedMac(store, macIdHex, host) != null

        override fun removeTrustedMac(macIdHex: String) {
            val id = TrustedMacStoreCodec.normalizeNonZeroHex32(macIdHex) ?: return
            store.remove(id)
        }

        override fun removeTrustedMacMatching(macIdHex: String?, host: String) {
            val id = TrustedMacStoreCodec.normalizeNonZeroHex32(macIdHex)
            if (id != null && store.remove(id) != null) return
            val keys = store.values.filter { it.lastHost.equals(host.trim(), ignoreCase = true) }.map { it.macIdHex }
            keys.forEach { store.remove(it) }
        }
    }

    private data class PollStep(
        val status: Int,
        val s0: String = "",
        val s1: String = "",
        val onStep: (() -> Unit)? = null,
    )

    private class ScriptedPairingSender(
        private val steps: ArrayDeque<PollStep>,
        private val startResult: Int = 0,
    ) : SenderBridge {
        override var isOpen: Boolean = true
        var lastSavedTokenSent: String? = null
        var lastDeviceNameSent: String? = null
        var lastClientIdSent: String? = null
        var audioFramesSent: Int = 0

        override fun connect(host: String, port: Int, sampleRate: Int): Int = 0

        override fun startPairing(
            host: String,
            port: Int,
            sampleRate: Int,
            clientIdHex: String,
            deviceName: String,
            savedTokenHex: String,
        ): Int {
            lastClientIdSent = clientIdHex
            lastDeviceNameSent = deviceName
            lastSavedTokenSent = savedTokenHex
            return startResult
        }

        override fun submitPairPin(pinCode: String): Int = 0

        override fun pollPairing(outStrings: Array<String>): Int {
            val step = steps.removeFirstOrNull() ?: PollStep(NativeContract.PAIR_STATUS_WAITING)
            step.onStep?.invoke()
            if (step.s0.isNotEmpty()) outStrings[0] = step.s0
            if (step.s1.isNotEmpty()) outStrings[1] = step.s1
            return step.status
        }

        override fun disconnect() {}
        override fun setMuted(muted: Boolean) {}
        override fun sendPcm16(pcm: ShortArray, sampleCount: Int): Int {
            audioFramesSent += 1
            return 1
        }
        override fun sendHeartbeat(): Int = 0
        override fun getStats(outStats: FloatArray): Int = 0
        override fun close() {
            isOpen = false
        }
    }

    @Test
    fun pinInputSanitizesPasteAndValidatesFourAsciiDigits() {
        assertEquals("", PinInputHelper.sanitize(""))
        assertEquals("4821", PinInputHelper.sanitize("4821"))
        assertEquals("4821", PinInputHelper.sanitize("48 21"))
        assertEquals("4821", PinInputHelper.sanitize("PIN: 48-21-99"))
        assertEquals("009", PinInputHelper.sanitize("a0b0c9"))

        assertTrue(PinInputHelper.isComplete("0000"))
        assertTrue(PinInputHelper.isComplete("4821"))
        assertFalse(PinInputHelper.isComplete("482"))
        assertFalse(PinInputHelper.isComplete("48219"))
        assertFalse(PinInputHelper.isComplete("48a1"))
    }

    @Test
    fun trustedMacCodecRoundTripsJsonAndMatchesByIdThenHost() {
        val clientId = TrustedMacStoreCodec.generateClientIdHex()
        assertNotNull(TrustedMacStoreCodec.normalizeNonZeroHex32(clientId))
        assertNull(TrustedMacStoreCodec.normalizeNonZeroHex32("0".repeat(32)))

        val mac1 = TrustedMac(
            macIdHex = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            authTokenHex = "11111111111111111111111111111111",
            displayName = "성빈의 \"MacBook Pro\" \\ Studio",
            lastHost = "192.168.1.42",
        )
        val mac2 = TrustedMac(
            macIdHex = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
            authTokenHex = "22222222222222222222222222222222",
            displayName = "Office Mac",
            lastHost = "10.0.0.15",
        )

        val encoded = TrustedMacStoreCodec.encode(linkedMapOf(mac1.macIdHex to mac1, mac2.macIdHex to mac2))
        val decoded = TrustedMacStoreCodec.decode(encoded)
        assertEquals(2, decoded.size)
        assertEquals(mac1, decoded[mac1.macIdHex])
        assertEquals(mac2, decoded[mac2.macIdHex])

        // Matches by macIdHex even if IP changed.
        assertEquals(
            mac1,
            TrustedMacStoreCodec.findTrustedMac(decoded, mac1.macIdHex, "192.168.99.99"),
        )
        // Falls back to lastHost for manual IP connections without macIdHex.
        assertEquals(
            mac2,
            TrustedMacStoreCodec.findTrustedMac(decoded, null, "10.0.0.15"),
        )
        assertNull(TrustedMacStoreCodec.findTrustedMac(decoded, null, "10.0.0.99"))
    }

    @Test
    fun firstTimePinFlowDeduplicatesRepeatedPollsAndPersistsTokenOnApproval() {
        val repo = InMemoryTrustedMacRepo()
        val awaitingSubmit = AtomicBoolean(false)
        val pinRequiredEvents = mutableListOf<Int>()
        val pinInvalidEvents = mutableListOf<Int>()

        val macId = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        val token = "fedcba9876543210fedcba9876543210"

        val steps = ArrayDeque(
            listOf(
                PollStep(NativeContract.PAIR_STATUS_WAITING),
                PollStep(NativeContract.PAIR_STATUS_PIN_REQUIRED, s0 = "5"),
                // Repeated poll while user types must NOT fire duplicate onPinRequired
                PollStep(NativeContract.PAIR_STATUS_PIN_REQUIRED, s0 = "5"),
                // User submits wrong PIN
                PollStep(
                    NativeContract.PAIR_STATUS_PIN_INVALID,
                    s0 = "4",
                    onStep = { awaitingSubmit.set(true) },
                ),
                // Repeated poll while user types retry must NOT wipe input again
                PollStep(NativeContract.PAIR_STATUS_PIN_INVALID, s0 = "4"),
                // User submits right PIN -> APPROVED
                PollStep(NativeContract.PAIR_STATUS_APPROVED, s0 = macId, s1 = token),
            ),
        )

        val sender = ScriptedPairingSender(steps)
        val runner = PairingHandshakeRunner(sender, repo, pollIntervalMs = 0L, sleepFn = {})

        val outcome = runner.execute(
            host = "192.168.1.42",
            port = 51234,
            label = "Sungbin's MacBook Pro",
            macIdHex = macId,
            deviceName = "Galaxy S26 Ultra",
            isCancelled = { false },
            awaitingPinSubmitResult = awaitingSubmit,
            listener = object : PairingProgressListener {
                override fun onPinRequired(remainingAttempts: Int) {
                    pinRequiredEvents.add(remainingAttempts)
                }

                override fun onPinInvalid(remainingAttempts: Int) {
                    pinInvalidEvents.add(remainingAttempts)
                }
            },
        )

        assertEquals(PairingOutcome.Approved(macId, token), outcome)
        assertEquals(0, sender.audioFramesSent)
        assertEquals("", sender.lastSavedTokenSent)
        assertEquals("Galaxy S26 Ultra", sender.lastDeviceNameSent)
        assertEquals(listOf(5), pinRequiredEvents)
        assertEquals(listOf(4), pinInvalidEvents)
        assertEquals(token, repo.getTokenFor(macId, "192.168.1.42"))
        assertTrue(repo.isTrustedMac(macId, "192.168.1.42"))
    }

    @Test
    fun fastReconnectSendsSavedTokenAndApprovesWithoutPinPrompt() {
        val macId = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        val savedToken = "1234567890abcdef1234567890abcdef"
        val repo = InMemoryTrustedMacRepo().apply {
            saveTrustedMac(macId, savedToken, "Studio Mac", "192.168.1.42")
        }

        val sender = ScriptedPairingSender(
            ArrayDeque(
                listOf(
                    PollStep(NativeContract.PAIR_STATUS_APPROVED, s0 = macId, s1 = savedToken),
                ),
            ),
        )
        val runner = PairingHandshakeRunner(sender, repo, pollIntervalMs = 0L, sleepFn = {})
        var pinPrompted = false

        val outcome = runner.execute(
            host = "192.168.1.42",
            port = 55000,
            label = "Studio Mac",
            macIdHex = macId,
            deviceName = "Pixel 9",
            isCancelled = { false },
            awaitingPinSubmitResult = AtomicBoolean(false),
            listener = object : PairingProgressListener {
                override fun onPinRequired(remainingAttempts: Int) {
                    pinPrompted = true
                }

                override fun onPinInvalid(remainingAttempts: Int) {
                    pinPrompted = true
                }
            },
        )

        assertFalse(pinPrompted)
        assertEquals(savedToken, sender.lastSavedTokenSent)
        assertEquals(PairingOutcome.Approved(macId, savedToken), outcome)
    }

    @Test
    fun revocationClearsStaleTokenAndReportsPairingRevoked() {
        val macId = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        val staleToken = "99999999999999999999999999999999"
        val repo = InMemoryTrustedMacRepo().apply {
            saveTrustedMac(macId, staleToken, "Studio Mac", "192.168.1.42")
        }

        val sender = ScriptedPairingSender(
            ArrayDeque(listOf(PollStep(NativeContract.PAIR_STATUS_REVOKED))),
        )
        val runner = PairingHandshakeRunner(sender, repo, pollIntervalMs = 0L, sleepFn = {})

        val outcome = runner.execute(
            host = "192.168.1.42",
            port = 55000,
            label = "Studio Mac",
            macIdHex = macId,
            deviceName = "Pixel 9",
            isCancelled = { false },
            awaitingPinSubmitResult = AtomicBoolean(false),
            listener = object : PairingProgressListener {
                override fun onPinRequired(remainingAttempts: Int) {}
                override fun onPinInvalid(remainingAttempts: Int) {}
            },
        )

        assertEquals(
            PairingOutcome.Failed(StreamingError.PairingRevoked, staleTokenRemoved = true),
            outcome,
        )
        assertFalse(repo.isTrustedMac(macId, "192.168.1.42"))
        assertEquals("", repo.getTokenFor(macId, "192.168.1.42"))
    }

    @Test
    fun handlesCancelledTooManyAttemptsAndTimeoutOutcomes() {
        val cases = listOf(
            NativeContract.PAIR_STATUS_REJECTED_CANCELLED to StreamingError.PairingCancelled,
            NativeContract.PAIR_STATUS_REJECTED_TOO_MANY_ATTEMPTS to StreamingError.PairingTooManyAttempts,
            NativeContract.PAIR_STATUS_TIMED_OUT to StreamingError.PairingTimedOut,
        )
        for ((status, expectedError) in cases) {
            val repo = InMemoryTrustedMacRepo()
            val sender = ScriptedPairingSender(ArrayDeque(listOf(PollStep(status))))
            val runner = PairingHandshakeRunner(sender, repo, pollIntervalMs = 0L, sleepFn = {})

            val outcome = runner.execute(
                host = "192.168.1.42",
                port = 55000,
                label = "Studio Mac",
                macIdHex = null,
                deviceName = "Pixel 9",
                isCancelled = { false },
                awaitingPinSubmitResult = AtomicBoolean(false),
                listener = object : PairingProgressListener {
                    override fun onPinRequired(remainingAttempts: Int) {}
                    override fun onPinInvalid(remainingAttempts: Int) {}
                },
            )
            assertEquals(PairingOutcome.Failed(expectedError, staleTokenRemoved = false), outcome)
            assertTrue(repo.store.isEmpty())
        }
    }

    @Test
    fun pairingStatesAreHandledByNotificationPolicies() {
        assertTrue(
            NotificationPersistencePolicy.shouldRepostOnDismiss(
                ConnectionState.PAIRING_REQUESTING,
                isStopping = false,
            ),
        )
        assertTrue(
            NotificationPersistencePolicy.shouldRepostOnDismiss(
                ConnectionState.PAIRING_PIN_REQUIRED,
                isStopping = false,
            ),
        )
        assertEquals(
            StreamingNotificationMode.CONNECTING,
            StreamingNotificationPolicy.modeFor(ConnectionState.PAIRING_REQUESTING, isMuted = false),
        )
        assertEquals(
            StreamingNotificationMode.CONNECTING,
            StreamingNotificationPolicy.modeFor(ConnectionState.PAIRING_PIN_REQUIRED, isMuted = false),
        )
    }
}
