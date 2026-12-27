//! Wire protocol for DroidToMac Mic UDP audio streaming.
//!
//! All multi-byte integer fields and PCM16 audio samples are encoded in
//! little-endian byte order, matching ARM64 Android and x86_64/ARM64 macOS
//! natively. Every encode and decode function operates on caller-supplied
//! slices with zero heap allocations.

use thiserror::Error;

/// ASCII magic bytes `"DTMM"` (`0x44, 0x54, 0x4D, 0x4D`).
pub const MAGIC: [u8; 4] = *b"DTMM";

/// Current wire protocol version.
pub const PROTOCOL_VERSION: u8 = 1;

/// Fixed packet header size in bytes (32 bytes, 4-byte aligned).
pub const HEADER_SIZE: usize = 32;

/// Safe maximum UDP payload size (bytes) to avoid IP fragmentation on Wi-Fi.
pub const MAX_PACKET_SIZE: usize = 1200;

/// Maximum audio payload bytes inside a single UDP datagram.
pub const MAX_PAYLOAD_BYTES: usize = MAX_PACKET_SIZE - HEADER_SIZE;

/// Maximum PCM16 samples (across all channels) inside a single UDP datagram.
pub const MAX_PCM16_SAMPLES: usize = MAX_PAYLOAD_BYTES / 2;

/// Default audio sample rate in Hz (48 kHz).
pub const DEFAULT_SAMPLE_RATE: u32 = 48_000;

/// Default channel count (mono).
pub const DEFAULT_CHANNELS: u8 = 1;

/// Default frame size in samples per channel (10 ms at 48 kHz = 480 samples).
pub const DEFAULT_FRAME_SAMPLES: u16 = 480;

/// Minimum supported sample rate in Hz.
pub const MIN_SAMPLE_RATE: u32 = 8_000;

/// Maximum supported sample rate in Hz.
pub const MAX_SAMPLE_RATE: u32 = 192_000;

/// Maximum supported channels in protocol v1.
pub const MAX_CHANNELS: u8 = 2;

/// Bitflag indicating the sender microphone is currently muted.
pub const FLAG_MUTED: u8 = 0x01;

/// mDNS/Bonjour service type advertised by the macOS receiver.
pub const MDNS_SERVICE_TYPE: &str = "_droidtomac._udp.";

/// Byte length of pairing identifiers (`client_id`, `mac_id`).
pub const PAIR_ID_LEN: usize = 16;

/// Byte length of the per-device pairing secret (`auth_token`).
pub const PAIR_TOKEN_LEN: usize = 16;

/// Byte length of a 4-digit ASCII PIN code (`'0'..='9'`).
pub const PAIR_PIN_LEN: usize = 4;

/// Maximum UTF-8 byte length of a client display name in `PairRequest`.
pub const MAX_DEVICE_NAME_BYTES: usize = 64;

/// Default maximum PIN verification attempts per pairing challenge.
pub const PAIR_DEFAULT_MAX_ATTEMPTS: u8 = 5;

/// Default validity duration (seconds) of a generated 4-digit pairing PIN.
pub const PAIR_PIN_TTL_SECS: u64 = 60;

/// Minimum payload bytes for `PairRequest` (`client_id` + `auth_token` + `name_len`).
pub const PAIR_REQUEST_MIN_PAYLOAD: usize = PAIR_ID_LEN + PAIR_TOKEN_LEN + 1;

/// Maximum payload bytes for `PairRequest`.
pub const PAIR_REQUEST_MAX_PAYLOAD: usize = PAIR_REQUEST_MIN_PAYLOAD + MAX_DEVICE_NAME_BYTES;

/// Exact payload bytes for `PairPinRequired` (`client_id` + `remaining_attempts`).
pub const PAIR_PIN_REQUIRED_PAYLOAD: usize = PAIR_ID_LEN + 1;

/// Exact payload bytes for `PairPinSubmit` (`client_id` + 4-byte ASCII PIN).
pub const PAIR_PIN_SUBMIT_PAYLOAD: usize = PAIR_ID_LEN + PAIR_PIN_LEN;

/// Exact payload bytes for `PairPinInvalid` (`client_id` + `remaining_attempts`).
pub const PAIR_PIN_INVALID_PAYLOAD: usize = PAIR_ID_LEN + 1;

/// Exact payload bytes for `PairApproved` (`client_id` + `mac_id` + `auth_token` + `authorized_session_id`).
pub const PAIR_APPROVED_PAYLOAD: usize = PAIR_ID_LEN + PAIR_ID_LEN + PAIR_TOKEN_LEN + 4;

/// Exact payload bytes for `PairRejected` (`client_id` + `reason`).
pub const PAIR_REJECTED_PAYLOAD: usize = PAIR_ID_LEN + 1;

/// Packet type discriminant on the wire.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum PacketType {
    /// PCM16 audio frame payload.
    Audio = 1,
    /// Periodic keepalive with no audio payload.
    Heartbeat = 2,
    /// Optional receiver acknowledgement to a heartbeat or control packet.
    ControlAck = 3,
    /// Graceful session termination from sender or receiver.
    Disconnect = 4,
    /// Android -> Mac request to pair or reconnect using a saved token.
    PairRequest = 5,
    /// Mac -> Android challenge indicating a 4-digit PIN is required on the Mac screen.
    PairPinRequired = 6,
    /// Android -> Mac submission of the 4-digit ASCII PIN code.
    PairPinSubmit = 7,
    /// Mac -> Android notice that a submitted PIN was wrong, with remaining attempts.
    PairPinInvalid = 8,
    /// Mac -> Android authorization granting a session ID and persisted auth token.
    PairApproved = 9,
    /// Mac -> Android rejection, timeout, cancellation, or mid-stream revocation.
    PairRejected = 10,
}

impl PacketType {
    /// Convert a wire byte into a [`PacketType`].
    pub fn from_u8(value: u8) -> Option<Self> {
        match value {
            1 => Some(Self::Audio),
            2 => Some(Self::Heartbeat),
            3 => Some(Self::ControlAck),
            4 => Some(Self::Disconnect),
            5 => Some(Self::PairRequest),
            6 => Some(Self::PairPinRequired),
            7 => Some(Self::PairPinSubmit),
            8 => Some(Self::PairPinInvalid),
            9 => Some(Self::PairApproved),
            10 => Some(Self::PairRejected),
            _ => None,
        }
    }

    /// Returns true for pairing handshake/revocation packet types (`5..=10`).
    #[inline]
    pub fn is_pairing(self) -> bool {
        matches!(
            self,
            Self::PairRequest
                | Self::PairPinRequired
                | Self::PairPinSubmit
                | Self::PairPinInvalid
                | Self::PairApproved
                | Self::PairRejected
        )
    }
}

/// Wire reason code carried in [`PacketType::PairRejected`].
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum PairRejectReason {
    /// Mac user cancelled the active PIN pairing prompt.
    CancelledByMac = 1,
    /// Pending PIN expired before successful verification.
    Timeout = 2,
    /// Mac owner revoked trust for this device.
    Revoked = 3,
    /// Client exhausted all allowed PIN entry attempts.
    TooManyAttempts = 4,
}

impl PairRejectReason {
    /// Convert a wire byte into a [`PairRejectReason`].
    pub fn from_u8(value: u8) -> Option<Self> {
        match value {
            1 => Some(Self::CancelledByMac),
            2 => Some(Self::Timeout),
            3 => Some(Self::Revoked),
            4 => Some(Self::TooManyAttempts),
            _ => None,
        }
    }
}

/// Errors produced when encoding or decoding protocol packets.
#[derive(Debug, Error, Clone, PartialEq, Eq)]
pub enum ProtocolError {
    #[error("packet too short: got {actual} bytes, need at least {expected}")]
    PacketTooShort { actual: usize, expected: usize },

    #[error("packet exceeds maximum MTU size ({actual} > {max})")]
    PacketTooLarge { actual: usize, max: usize },

    #[error("destination buffer too small: got {actual} bytes, need {required}")]
    BufferTooSmall { actual: usize, required: usize },

    #[error("invalid magic bytes: {0:?}")]
    InvalidMagic([u8; 4]),

    #[error("unsupported protocol version: {0}")]
    UnsupportedVersion(u8),

    #[error("unknown packet type: {0}")]
    InvalidPacketType(u8),

    #[error("invalid sample rate: {0} Hz")]
    InvalidSampleRate(u32),

    #[error("invalid channel count: {0}")]
    InvalidChannels(u8),

    #[error("invalid frame_samples {frame_samples} for packet type {packet_type:?}")]
    InvalidFrameSamples {
        packet_type: PacketType,
        frame_samples: u16,
    },

    #[error("payload length mismatch: got {actual} bytes, header expects {expected}")]
    PayloadLengthMismatch { actual: usize, expected: usize },

    #[error("sample count mismatch: got {actual} samples, header expects {expected}")]
    SampleCountMismatch { actual: usize, expected: usize },

    #[error("device name length {actual} exceeds maximum {max} bytes")]
    InvalidNameLength { actual: usize, max: usize },

    #[error("invalid UTF-8 string in pairing payload")]
    InvalidUtf8,

    #[error("invalid 4-digit ASCII PIN code")]
    InvalidPin,

    #[error("invalid pairing rejection reason code: {0}")]
    InvalidRejectReason(u8),
}

/// Fixed 32-byte DroidToMac Mic UDP packet header.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct PacketHeader {
    /// Protocol version (must be [`PROTOCOL_VERSION`]).
    pub version: u8,
    /// Packet type.
    pub packet_type: PacketType,
    /// Bitflags (see `FLAG_*` constants).
    pub flags: u8,
    /// Number of interleaved audio channels (1 = mono, 2 = stereo).
    pub channels: u8,
    /// Sender session identifier; changes on every reconnect.
    pub session_id: u32,
    /// Monotonically increasing sequence number for `Audio` packets.
    pub seq: u32,
    /// Cumulative sample timestamp since session start (in frames per channel).
    pub timestamp_samples: u64,
    /// Audio stream sample rate in Hz (e.g. 48000).
    pub sample_rate: u32,
    /// Number of frames per channel in the audio payload (0 for non-Audio packets).
    pub frame_samples: u16,
}

impl PacketHeader {
    /// Construct a valid `Audio` packet header with default v1 metadata.
    pub fn audio(
        session_id: u32,
        seq: u32,
        timestamp_samples: u64,
        sample_rate: u32,
        channels: u8,
        frame_samples: u16,
        muted: bool,
    ) -> Self {
        Self {
            version: PROTOCOL_VERSION,
            packet_type: PacketType::Audio,
            flags: if muted { FLAG_MUTED } else { 0 },
            channels,
            session_id,
            seq,
            timestamp_samples,
            sample_rate,
            frame_samples,
        }
    }

    /// Construct a valid control packet header (`Heartbeat`, `ControlAck`, or `Disconnect`).
    pub fn control(
        packet_type: PacketType,
        session_id: u32,
        seq: u32,
        timestamp_samples: u64,
        sample_rate: u32,
        channels: u8,
        muted: bool,
    ) -> Self {
        Self {
            version: PROTOCOL_VERSION,
            packet_type,
            flags: if muted { FLAG_MUTED } else { 0 },
            channels,
            session_id,
            seq,
            timestamp_samples,
            sample_rate,
            frame_samples: 0,
        }
    }

    /// Returns true if [`FLAG_MUTED`] is set.
    #[inline]
    pub fn is_muted(&self) -> bool {
        (self.flags & FLAG_MUTED) != 0
    }

    /// Total number of PCM16 samples across all channels described by this header.
    #[inline]
    pub fn total_samples(&self) -> usize {
        usize::from(self.frame_samples) * usize::from(self.channels)
    }

    /// Expected fixed payload byte length described by this header.
    ///
    /// For [`PacketType::PairRequest`], returns [`PAIR_REQUEST_MIN_PAYLOAD`];
    /// the exact payload length depends on the encoded `name_len` byte.
    #[inline]
    pub fn expected_payload_bytes(&self) -> usize {
        match self.packet_type {
            PacketType::Audio => self.total_samples() * 2,
            PacketType::Heartbeat | PacketType::ControlAck | PacketType::Disconnect => 0,
            PacketType::PairRequest => PAIR_REQUEST_MIN_PAYLOAD,
            PacketType::PairPinRequired => PAIR_PIN_REQUIRED_PAYLOAD,
            PacketType::PairPinSubmit => PAIR_PIN_SUBMIT_PAYLOAD,
            PacketType::PairPinInvalid => PAIR_PIN_INVALID_PAYLOAD,
            PacketType::PairApproved => PAIR_APPROVED_PAYLOAD,
            PacketType::PairRejected => PAIR_REJECTED_PAYLOAD,
        }
    }

    /// Validate semantic constraints on header fields.
    pub fn validate(&self) -> Result<(), ProtocolError> {
        if self.version != PROTOCOL_VERSION {
            return Err(ProtocolError::UnsupportedVersion(self.version));
        }
        if !(MIN_SAMPLE_RATE..=MAX_SAMPLE_RATE).contains(&self.sample_rate) {
            return Err(ProtocolError::InvalidSampleRate(self.sample_rate));
        }
        if self.channels == 0 || self.channels > MAX_CHANNELS {
            return Err(ProtocolError::InvalidChannels(self.channels));
        }
        match self.packet_type {
            PacketType::Audio => {
                if self.frame_samples == 0 {
                    return Err(ProtocolError::InvalidFrameSamples {
                        packet_type: self.packet_type,
                        frame_samples: self.frame_samples,
                    });
                }
                let total_bytes = HEADER_SIZE + self.expected_payload_bytes();
                if total_bytes > MAX_PACKET_SIZE {
                    return Err(ProtocolError::PacketTooLarge {
                        actual: total_bytes,
                        max: MAX_PACKET_SIZE,
                    });
                }
            }
            PacketType::Heartbeat
            | PacketType::ControlAck
            | PacketType::Disconnect
            | PacketType::PairRequest
            | PacketType::PairPinRequired
            | PacketType::PairPinSubmit
            | PacketType::PairPinInvalid
            | PacketType::PairApproved
            | PacketType::PairRejected => {
                if self.frame_samples != 0 {
                    return Err(ProtocolError::InvalidFrameSamples {
                        packet_type: self.packet_type,
                        frame_samples: self.frame_samples,
                    });
                }
            }
        }
        Ok(())
    }

    /// Encode this header into the first [`HEADER_SIZE`] bytes of `out`.
    pub fn encode(&self, out: &mut [u8]) -> Result<usize, ProtocolError> {
        self.validate()?;
        if out.len() < HEADER_SIZE {
            return Err(ProtocolError::BufferTooSmall {
                actual: out.len(),
                required: HEADER_SIZE,
            });
        }
        out[0..4].copy_from_slice(&MAGIC);
        out[4] = self.version;
        out[5] = self.packet_type as u8;
        out[6] = self.flags;
        out[7] = self.channels;
        out[8..12].copy_from_slice(&self.session_id.to_le_bytes());
        out[12..16].copy_from_slice(&self.seq.to_le_bytes());
        out[16..24].copy_from_slice(&self.timestamp_samples.to_le_bytes());
        out[24..28].copy_from_slice(&self.sample_rate.to_le_bytes());
        out[28..30].copy_from_slice(&self.frame_samples.to_le_bytes());
        out[30..32].copy_from_slice(&0u16.to_le_bytes());
        Ok(HEADER_SIZE)
    }

    /// Decode a [`PacketHeader`] from the first [`HEADER_SIZE`] bytes of `buf`.
    pub fn decode(buf: &[u8]) -> Result<Self, ProtocolError> {
        if buf.len() < HEADER_SIZE {
            return Err(ProtocolError::PacketTooShort {
                actual: buf.len(),
                expected: HEADER_SIZE,
            });
        }
        let magic: [u8; 4] = [buf[0], buf[1], buf[2], buf[3]];
        if magic != MAGIC {
            return Err(ProtocolError::InvalidMagic(magic));
        }
        let version = buf[4];
        if version != PROTOCOL_VERSION {
            return Err(ProtocolError::UnsupportedVersion(version));
        }
        let packet_type =
            PacketType::from_u8(buf[5]).ok_or(ProtocolError::InvalidPacketType(buf[5]))?;
        let flags = buf[6];
        let channels = buf[7];
        let session_id = u32::from_le_bytes([buf[8], buf[9], buf[10], buf[11]]);
        let seq = u32::from_le_bytes([buf[12], buf[13], buf[14], buf[15]]);
        let timestamp_samples = u64::from_le_bytes([
            buf[16], buf[17], buf[18], buf[19], buf[20], buf[21], buf[22], buf[23],
        ]);
        let sample_rate = u32::from_le_bytes([buf[24], buf[25], buf[26], buf[27]]);
        let frame_samples = u16::from_le_bytes([buf[28], buf[29]]);

        let header = Self {
            version,
            packet_type,
            flags,
            channels,
            session_id,
            seq,
            timestamp_samples,
            sample_rate,
            frame_samples,
        };
        header.validate()?;
        Ok(header)
    }
}

/// Zero-copy view of a decoded UDP packet.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct DecodedPacket<'a> {
    pub header: PacketHeader,
    pub payload: &'a [u8],
}

impl<'a> DecodedPacket<'a> {
    /// Decode little-endian PCM16 payload samples into `dst`, returning the number of samples written.
    pub fn read_pcm16_into(&self, dst: &mut [i16]) -> Result<usize, ProtocolError> {
        let count = self.header.total_samples();
        if dst.len() < count {
            return Err(ProtocolError::BufferTooSmall {
                actual: dst.len(),
                required: count,
            });
        }
        let (chunks, _) = self.payload.as_chunks::<2>();
        for (dst_sample, &chunk) in dst.iter_mut().zip(chunks) {
            *dst_sample = i16::from_le_bytes(chunk);
        }
        Ok(count)
    }

    /// Decode little-endian PCM16 payload samples as normalized `f32` in `[-1.0, 1.0]` into `dst`.
    pub fn read_pcm16_as_f32_into(&self, dst: &mut [f32]) -> Result<usize, ProtocolError> {
        let count = self.header.total_samples();
        if dst.len() < count {
            return Err(ProtocolError::BufferTooSmall {
                actual: dst.len(),
                required: count,
            });
        }
        const INV_SCALE: f32 = 1.0 / 32768.0;
        let (chunks, _) = self.payload.as_chunks::<2>();
        for (dst_sample, &chunk) in dst.iter_mut().zip(chunks) {
            let s = i16::from_le_bytes(chunk);
            *dst_sample = (f32::from(s) * INV_SCALE).clamp(-1.0, 1.0);
        }
        Ok(count)
    }
}

/// Encode an `Audio` packet containing `samples` (PCM16 LE) into `out` without allocating.
/// Returns the total encoded packet byte length.
pub fn encode_audio_pcm16(
    header: &PacketHeader,
    samples: &[i16],
    out: &mut [u8],
) -> Result<usize, ProtocolError> {
    if header.packet_type != PacketType::Audio {
        return Err(ProtocolError::InvalidPacketType(header.packet_type as u8));
    }
    header.validate()?;
    let expected_samples = header.total_samples();
    if samples.len() != expected_samples {
        return Err(ProtocolError::SampleCountMismatch {
            actual: samples.len(),
            expected: expected_samples,
        });
    }
    let total_bytes = HEADER_SIZE + expected_samples * 2;
    if total_bytes > MAX_PACKET_SIZE {
        return Err(ProtocolError::PacketTooLarge {
            actual: total_bytes,
            max: MAX_PACKET_SIZE,
        });
    }
    if out.len() < total_bytes {
        return Err(ProtocolError::BufferTooSmall {
            actual: out.len(),
            required: total_bytes,
        });
    }
    header.encode(&mut out[..HEADER_SIZE])?;
    let payload_out = &mut out[HEADER_SIZE..total_bytes];
    let (chunks, _) = payload_out.as_chunks_mut::<2>();
    for (&sample, chunk) in samples.iter().zip(chunks) {
        *chunk = sample.to_le_bytes();
    }
    Ok(total_bytes)
}

/// Encode a zero-payload control packet (`Heartbeat`, `ControlAck`, or `Disconnect`)
/// into `out` without allocating. Returns [`HEADER_SIZE`].
pub fn encode_control(header: &PacketHeader, out: &mut [u8]) -> Result<usize, ProtocolError> {
    if !matches!(
        header.packet_type,
        PacketType::Heartbeat | PacketType::ControlAck | PacketType::Disconnect
    ) {
        return Err(ProtocolError::InvalidPacketType(header.packet_type as u8));
    }
    header.encode(out)
}

/// Safely truncate a UTF-8 device name so its byte length is at most
/// [`MAX_DEVICE_NAME_BYTES`] (64 bytes) without splitting a multi-byte character.
pub fn truncate_utf8_name(name: &str) -> &str {
    if name.len() <= MAX_DEVICE_NAME_BYTES {
        return name;
    }
    let mut end = MAX_DEVICE_NAME_BYTES;
    while end > 0 && !name.is_char_boundary(end) {
        end -= 1;
    }
    &name[..end]
}

/// Returns true iff every byte in `pin` is an ASCII digit `'0'..='9'`.
#[inline]
pub fn is_valid_pin(pin: &[u8; PAIR_PIN_LEN]) -> bool {
    pin.iter().all(|b| b.is_ascii_digit())
}

/// Parse a 4-character ASCII digit string (e.g. `"0482"`) into `[u8; 4]`.
pub fn parse_pin_code(pin: &str) -> Option<[u8; PAIR_PIN_LEN]> {
    let bytes = pin.as_bytes();
    if bytes.len() != PAIR_PIN_LEN {
        return None;
    }
    let arr: [u8; PAIR_PIN_LEN] = [bytes[0], bytes[1], bytes[2], bytes[3]];
    if is_valid_pin(&arr) {
        Some(arr)
    } else {
        None
    }
}

/// Constant-time equality comparison for fixed-length secrets (tokens and PINs).
#[inline(never)]
pub fn constant_time_eq<const N: usize>(a: &[u8; N], b: &[u8; N]) -> bool {
    let mut diff: u8 = 0;
    for i in 0..N {
        diff |= std::hint::black_box(a[i] ^ b[i]);
    }
    std::hint::black_box(diff) == 0
}

/// Encode a 16-byte identifier or token into 32 lowercase ASCII hex bytes without allocating.
pub fn hex_encode_16_into(bytes: &[u8; PAIR_ID_LEN], out: &mut [u8; 32]) {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    for (i, &b) in bytes.iter().enumerate() {
        out[2 * i] = HEX[(b >> 4) as usize];
        out[2 * i + 1] = HEX[(b & 0x0F) as usize];
    }
}

/// Encode a 16-byte identifier or token as a 32-character lowercase hex string.
pub fn hex_encode_16(bytes: &[u8; PAIR_ID_LEN]) -> String {
    let mut buf = [0u8; 32];
    hex_encode_16_into(bytes, &mut buf);
    // SAFETY: `HEX` contains only ASCII bytes.
    String::from_utf8(buf.to_vec()).expect("valid ascii hex")
}

/// Decode a 32-character hex string (case-insensitive) into 16 bytes.
pub fn hex_decode_16(hex: &str) -> Option<[u8; PAIR_ID_LEN]> {
    let bytes = hex.as_bytes();
    if bytes.len() != 32 {
        return None;
    }
    let nibble = |c: u8| -> Option<u8> {
        match c {
            b'0'..=b'9' => Some(c - b'0'),
            b'a'..=b'f' => Some(c - b'a' + 10),
            b'A'..=b'F' => Some(c - b'A' + 10),
            _ => None,
        }
    };
    let mut out = [0u8; PAIR_ID_LEN];
    for i in 0..PAIR_ID_LEN {
        let hi = nibble(bytes[2 * i])?;
        let lo = nibble(bytes[2 * i + 1])?;
        out[i] = (hi << 4) | lo;
    }
    Some(out)
}

/// Decoded payload of [`PacketType::PairRequest`].
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct PairRequestPayload<'a> {
    pub client_id: [u8; PAIR_ID_LEN],
    pub auth_token: [u8; PAIR_TOKEN_LEN],
    pub device_name: &'a str,
}

impl<'a> PairRequestPayload<'a> {
    pub fn decode(packet: &DecodedPacket<'a>) -> Result<Self, ProtocolError> {
        if packet.header.packet_type != PacketType::PairRequest {
            return Err(ProtocolError::InvalidPacketType(
                packet.header.packet_type as u8,
            ));
        }
        let p = packet.payload;
        if p.len() < PAIR_REQUEST_MIN_PAYLOAD {
            return Err(ProtocolError::PayloadLengthMismatch {
                actual: p.len(),
                expected: PAIR_REQUEST_MIN_PAYLOAD,
            });
        }
        let name_len = usize::from(p[32]);
        if name_len > MAX_DEVICE_NAME_BYTES {
            return Err(ProtocolError::InvalidNameLength {
                actual: name_len,
                max: MAX_DEVICE_NAME_BYTES,
            });
        }
        let expected = PAIR_REQUEST_MIN_PAYLOAD + name_len;
        if p.len() != expected {
            return Err(ProtocolError::PayloadLengthMismatch {
                actual: p.len(),
                expected,
            });
        }
        let mut client_id = [0u8; PAIR_ID_LEN];
        let mut auth_token = [0u8; PAIR_TOKEN_LEN];
        client_id.copy_from_slice(&p[0..16]);
        auth_token.copy_from_slice(&p[16..32]);
        let device_name =
            std::str::from_utf8(&p[33..33 + name_len]).map_err(|_| ProtocolError::InvalidUtf8)?;
        Ok(Self {
            client_id,
            auth_token,
            device_name,
        })
    }
}

/// Decoded payload of [`PacketType::PairPinRequired`].
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct PairPinRequiredPayload {
    pub client_id: [u8; PAIR_ID_LEN],
    pub remaining_attempts: u8,
}

impl PairPinRequiredPayload {
    pub fn decode(packet: &DecodedPacket<'_>) -> Result<Self, ProtocolError> {
        if packet.header.packet_type != PacketType::PairPinRequired {
            return Err(ProtocolError::InvalidPacketType(
                packet.header.packet_type as u8,
            ));
        }
        let p = packet.payload;
        if p.len() != PAIR_PIN_REQUIRED_PAYLOAD {
            return Err(ProtocolError::PayloadLengthMismatch {
                actual: p.len(),
                expected: PAIR_PIN_REQUIRED_PAYLOAD,
            });
        }
        let mut client_id = [0u8; PAIR_ID_LEN];
        client_id.copy_from_slice(&p[0..16]);
        Ok(Self {
            client_id,
            remaining_attempts: p[16],
        })
    }
}

/// Decoded payload of [`PacketType::PairPinSubmit`].
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct PairPinSubmitPayload {
    pub client_id: [u8; PAIR_ID_LEN],
    pub pin: [u8; PAIR_PIN_LEN],
}

impl PairPinSubmitPayload {
    pub fn decode(packet: &DecodedPacket<'_>) -> Result<Self, ProtocolError> {
        if packet.header.packet_type != PacketType::PairPinSubmit {
            return Err(ProtocolError::InvalidPacketType(
                packet.header.packet_type as u8,
            ));
        }
        let p = packet.payload;
        if p.len() != PAIR_PIN_SUBMIT_PAYLOAD {
            return Err(ProtocolError::PayloadLengthMismatch {
                actual: p.len(),
                expected: PAIR_PIN_SUBMIT_PAYLOAD,
            });
        }
        let mut client_id = [0u8; PAIR_ID_LEN];
        let mut pin = [0u8; PAIR_PIN_LEN];
        client_id.copy_from_slice(&p[0..16]);
        pin.copy_from_slice(&p[16..20]);
        if !is_valid_pin(&pin) {
            return Err(ProtocolError::InvalidPin);
        }
        Ok(Self { client_id, pin })
    }
}

/// Decoded payload of [`PacketType::PairPinInvalid`].
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct PairPinInvalidPayload {
    pub client_id: [u8; PAIR_ID_LEN],
    pub remaining_attempts: u8,
}

impl PairPinInvalidPayload {
    pub fn decode(packet: &DecodedPacket<'_>) -> Result<Self, ProtocolError> {
        if packet.header.packet_type != PacketType::PairPinInvalid {
            return Err(ProtocolError::InvalidPacketType(
                packet.header.packet_type as u8,
            ));
        }
        let p = packet.payload;
        if p.len() != PAIR_PIN_INVALID_PAYLOAD {
            return Err(ProtocolError::PayloadLengthMismatch {
                actual: p.len(),
                expected: PAIR_PIN_INVALID_PAYLOAD,
            });
        }
        let mut client_id = [0u8; PAIR_ID_LEN];
        client_id.copy_from_slice(&p[0..16]);
        Ok(Self {
            client_id,
            remaining_attempts: p[16],
        })
    }
}

/// Decoded payload of [`PacketType::PairApproved`].
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct PairApprovedPayload {
    pub client_id: [u8; PAIR_ID_LEN],
    pub mac_id: [u8; PAIR_ID_LEN],
    pub auth_token: [u8; PAIR_TOKEN_LEN],
    pub authorized_session_id: u32,
}

impl PairApprovedPayload {
    pub fn decode(packet: &DecodedPacket<'_>) -> Result<Self, ProtocolError> {
        if packet.header.packet_type != PacketType::PairApproved {
            return Err(ProtocolError::InvalidPacketType(
                packet.header.packet_type as u8,
            ));
        }
        let p = packet.payload;
        if p.len() != PAIR_APPROVED_PAYLOAD {
            return Err(ProtocolError::PayloadLengthMismatch {
                actual: p.len(),
                expected: PAIR_APPROVED_PAYLOAD,
            });
        }
        let mut client_id = [0u8; PAIR_ID_LEN];
        let mut mac_id = [0u8; PAIR_ID_LEN];
        let mut auth_token = [0u8; PAIR_TOKEN_LEN];
        client_id.copy_from_slice(&p[0..16]);
        mac_id.copy_from_slice(&p[16..32]);
        auth_token.copy_from_slice(&p[32..48]);
        let authorized_session_id = u32::from_le_bytes([p[48], p[49], p[50], p[51]]);
        Ok(Self {
            client_id,
            mac_id,
            auth_token,
            authorized_session_id,
        })
    }
}

/// Decoded payload of [`PacketType::PairRejected`].
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct PairRejectedPayload {
    pub client_id: [u8; PAIR_ID_LEN],
    pub reason: PairRejectReason,
}

impl PairRejectedPayload {
    pub fn decode(packet: &DecodedPacket<'_>) -> Result<Self, ProtocolError> {
        if packet.header.packet_type != PacketType::PairRejected {
            return Err(ProtocolError::InvalidPacketType(
                packet.header.packet_type as u8,
            ));
        }
        let p = packet.payload;
        if p.len() != PAIR_REJECTED_PAYLOAD {
            return Err(ProtocolError::PayloadLengthMismatch {
                actual: p.len(),
                expected: PAIR_REJECTED_PAYLOAD,
            });
        }
        let mut client_id = [0u8; PAIR_ID_LEN];
        client_id.copy_from_slice(&p[0..16]);
        let reason =
            PairRejectReason::from_u8(p[16]).ok_or(ProtocolError::InvalidRejectReason(p[16]))?;
        Ok(Self { client_id, reason })
    }
}

/// Encode a `PairRequest` packet into `out` without heap allocations.
///
/// `device_name` is safely truncated on a UTF-8 character boundary to at most
/// [`MAX_DEVICE_NAME_BYTES`] (64) bytes.
pub fn encode_pair_request(
    sample_rate: u32,
    client_id: &[u8; PAIR_ID_LEN],
    auth_token: &[u8; PAIR_TOKEN_LEN],
    device_name: &str,
    out: &mut [u8],
) -> Result<usize, ProtocolError> {
    let truncated = truncate_utf8_name(device_name);
    let name_bytes = truncated.as_bytes();
    let total_len = HEADER_SIZE + PAIR_REQUEST_MIN_PAYLOAD + name_bytes.len();
    if out.len() < total_len {
        return Err(ProtocolError::BufferTooSmall {
            actual: out.len(),
            required: total_len,
        });
    }
    let header = PacketHeader::control(
        PacketType::PairRequest,
        0,
        0,
        0,
        sample_rate,
        DEFAULT_CHANNELS,
        false,
    );
    header.encode(&mut out[..HEADER_SIZE])?;
    let p = &mut out[HEADER_SIZE..total_len];
    p[0..16].copy_from_slice(client_id);
    p[16..32].copy_from_slice(auth_token);
    p[32] = name_bytes.len() as u8;
    p[33..33 + name_bytes.len()].copy_from_slice(name_bytes);
    Ok(total_len)
}

/// Encode a `PairPinRequired` packet into `out` without heap allocations.
pub fn encode_pair_pin_required(
    client_id: &[u8; PAIR_ID_LEN],
    remaining_attempts: u8,
    out: &mut [u8],
) -> Result<usize, ProtocolError> {
    let total_len = HEADER_SIZE + PAIR_PIN_REQUIRED_PAYLOAD;
    if out.len() < total_len {
        return Err(ProtocolError::BufferTooSmall {
            actual: out.len(),
            required: total_len,
        });
    }
    let header = PacketHeader::control(
        PacketType::PairPinRequired,
        0,
        0,
        0,
        DEFAULT_SAMPLE_RATE,
        DEFAULT_CHANNELS,
        false,
    );
    header.encode(&mut out[..HEADER_SIZE])?;
    let p = &mut out[HEADER_SIZE..total_len];
    p[0..16].copy_from_slice(client_id);
    p[16] = remaining_attempts;
    Ok(total_len)
}

/// Encode a `PairPinSubmit` packet into `out` without heap allocations.
pub fn encode_pair_pin_submit(
    client_id: &[u8; PAIR_ID_LEN],
    pin: &[u8; PAIR_PIN_LEN],
    out: &mut [u8],
) -> Result<usize, ProtocolError> {
    if !is_valid_pin(pin) {
        return Err(ProtocolError::InvalidPin);
    }
    let total_len = HEADER_SIZE + PAIR_PIN_SUBMIT_PAYLOAD;
    if out.len() < total_len {
        return Err(ProtocolError::BufferTooSmall {
            actual: out.len(),
            required: total_len,
        });
    }
    let header = PacketHeader::control(
        PacketType::PairPinSubmit,
        0,
        0,
        0,
        DEFAULT_SAMPLE_RATE,
        DEFAULT_CHANNELS,
        false,
    );
    header.encode(&mut out[..HEADER_SIZE])?;
    let p = &mut out[HEADER_SIZE..total_len];
    p[0..16].copy_from_slice(client_id);
    p[16..20].copy_from_slice(pin);
    Ok(total_len)
}

/// Encode a `PairPinInvalid` packet into `out` without heap allocations.
pub fn encode_pair_pin_invalid(
    client_id: &[u8; PAIR_ID_LEN],
    remaining_attempts: u8,
    out: &mut [u8],
) -> Result<usize, ProtocolError> {
    let total_len = HEADER_SIZE + PAIR_PIN_INVALID_PAYLOAD;
    if out.len() < total_len {
        return Err(ProtocolError::BufferTooSmall {
            actual: out.len(),
            required: total_len,
        });
    }
    let header = PacketHeader::control(
        PacketType::PairPinInvalid,
        0,
        0,
        0,
        DEFAULT_SAMPLE_RATE,
        DEFAULT_CHANNELS,
        false,
    );
    header.encode(&mut out[..HEADER_SIZE])?;
    let p = &mut out[HEADER_SIZE..total_len];
    p[0..16].copy_from_slice(client_id);
    p[16] = remaining_attempts;
    Ok(total_len)
}

/// Encode a `PairApproved` packet into `out` without heap allocations.
pub fn encode_pair_approved(
    client_id: &[u8; PAIR_ID_LEN],
    mac_id: &[u8; PAIR_ID_LEN],
    auth_token: &[u8; PAIR_TOKEN_LEN],
    authorized_session_id: u32,
    out: &mut [u8],
) -> Result<usize, ProtocolError> {
    let total_len = HEADER_SIZE + PAIR_APPROVED_PAYLOAD;
    if out.len() < total_len {
        return Err(ProtocolError::BufferTooSmall {
            actual: out.len(),
            required: total_len,
        });
    }
    let header = PacketHeader::control(
        PacketType::PairApproved,
        authorized_session_id,
        0,
        0,
        DEFAULT_SAMPLE_RATE,
        DEFAULT_CHANNELS,
        false,
    );
    header.encode(&mut out[..HEADER_SIZE])?;
    let p = &mut out[HEADER_SIZE..total_len];
    p[0..16].copy_from_slice(client_id);
    p[16..32].copy_from_slice(mac_id);
    p[32..48].copy_from_slice(auth_token);
    p[48..52].copy_from_slice(&authorized_session_id.to_le_bytes());
    Ok(total_len)
}

/// Encode a `PairRejected` packet into `out` without heap allocations.
pub fn encode_pair_rejected(
    client_id: &[u8; PAIR_ID_LEN],
    reason: PairRejectReason,
    out: &mut [u8],
) -> Result<usize, ProtocolError> {
    let total_len = HEADER_SIZE + PAIR_REJECTED_PAYLOAD;
    if out.len() < total_len {
        return Err(ProtocolError::BufferTooSmall {
            actual: out.len(),
            required: total_len,
        });
    }
    let header = PacketHeader::control(
        PacketType::PairRejected,
        0,
        0,
        0,
        DEFAULT_SAMPLE_RATE,
        DEFAULT_CHANNELS,
        false,
    );
    header.encode(&mut out[..HEADER_SIZE])?;
    let p = &mut out[HEADER_SIZE..total_len];
    p[0..16].copy_from_slice(client_id);
    p[16] = reason as u8;
    Ok(total_len)
}

/// Decode and validate a complete UDP datagram without allocating.
pub fn decode_packet(buf: &[u8]) -> Result<DecodedPacket<'_>, ProtocolError> {
    if buf.len() > MAX_PACKET_SIZE {
        return Err(ProtocolError::PacketTooLarge {
            actual: buf.len(),
            max: MAX_PACKET_SIZE,
        });
    }
    let header = PacketHeader::decode(buf)?;
    let payload = &buf[HEADER_SIZE..];
    match header.packet_type {
        PacketType::PairRequest => {
            if payload.len() < PAIR_REQUEST_MIN_PAYLOAD {
                return Err(ProtocolError::PayloadLengthMismatch {
                    actual: payload.len(),
                    expected: PAIR_REQUEST_MIN_PAYLOAD,
                });
            }
            let name_len = usize::from(payload[32]);
            if name_len > MAX_DEVICE_NAME_BYTES {
                return Err(ProtocolError::InvalidNameLength {
                    actual: name_len,
                    max: MAX_DEVICE_NAME_BYTES,
                });
            }
            let expected = PAIR_REQUEST_MIN_PAYLOAD + name_len;
            if payload.len() != expected {
                return Err(ProtocolError::PayloadLengthMismatch {
                    actual: payload.len(),
                    expected,
                });
            }
            if std::str::from_utf8(&payload[33..33 + name_len]).is_err() {
                return Err(ProtocolError::InvalidUtf8);
            }
        }
        PacketType::PairPinSubmit => {
            if payload.len() != PAIR_PIN_SUBMIT_PAYLOAD {
                return Err(ProtocolError::PayloadLengthMismatch {
                    actual: payload.len(),
                    expected: PAIR_PIN_SUBMIT_PAYLOAD,
                });
            }
            let pin = [payload[16], payload[17], payload[18], payload[19]];
            if !is_valid_pin(&pin) {
                return Err(ProtocolError::InvalidPin);
            }
        }
        PacketType::PairRejected => {
            if payload.len() != PAIR_REJECTED_PAYLOAD {
                return Err(ProtocolError::PayloadLengthMismatch {
                    actual: payload.len(),
                    expected: PAIR_REJECTED_PAYLOAD,
                });
            }
            if PairRejectReason::from_u8(payload[16]).is_none() {
                return Err(ProtocolError::InvalidRejectReason(payload[16]));
            }
        }
        _ => {
            let expected_payload = header.expected_payload_bytes();
            if payload.len() != expected_payload {
                return Err(ProtocolError::PayloadLengthMismatch {
                    actual: payload.len(),
                    expected: expected_payload,
                });
            }
        }
    }
    Ok(DecodedPacket { header, payload })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn audio_packet_round_trip() {
        let samples: Vec<i16> = (0..DEFAULT_FRAME_SAMPLES)
            .map(|i| ((i as i32 * 137) % 32767 - 16384) as i16)
            .collect();
        let header = PacketHeader::audio(
            0x1234_5678,
            42,
            42 * u64::from(DEFAULT_FRAME_SAMPLES),
            DEFAULT_SAMPLE_RATE,
            DEFAULT_CHANNELS,
            DEFAULT_FRAME_SAMPLES,
            true,
        );
        let mut wire = [0u8; MAX_PACKET_SIZE];
        let written = encode_audio_pcm16(&header, &samples, &mut wire).expect("encode ok");
        assert_eq!(
            written,
            HEADER_SIZE + usize::from(DEFAULT_FRAME_SAMPLES) * 2
        );
        assert_eq!(&wire[0..4], b"DTMM");

        let decoded = decode_packet(&wire[..written]).expect("decode ok");
        assert_eq!(decoded.header, header);
        assert!(decoded.header.is_muted());

        let mut out_i16 = vec![0i16; samples.len()];
        let count = decoded.read_pcm16_into(&mut out_i16).expect("read i16");
        assert_eq!(count, samples.len());
        assert_eq!(out_i16, samples);

        let mut out_f32 = vec![0.0f32; samples.len()];
        let count_f32 = decoded
            .read_pcm16_as_f32_into(&mut out_f32)
            .expect("read f32");
        assert_eq!(count_f32, samples.len());
        for (&s, &f) in samples.iter().zip(out_f32.iter()) {
            assert!((f - f32::from(s) / 32768.0).abs() < 1e-6);
            assert!((-1.0..=1.0).contains(&f));
        }
    }

    #[test]
    fn control_packets_round_trip() {
        for pkt_type in [
            PacketType::Heartbeat,
            PacketType::ControlAck,
            PacketType::Disconnect,
        ] {
            let header = PacketHeader::control(
                pkt_type,
                99,
                7,
                4800,
                DEFAULT_SAMPLE_RATE,
                DEFAULT_CHANNELS,
                false,
            );
            let mut wire = [0u8; HEADER_SIZE];
            let len = encode_control(&header, &mut wire).expect("encode control");
            assert_eq!(len, HEADER_SIZE);
            let decoded = decode_packet(&wire).expect("decode control");
            assert_eq!(decoded.header, header);
            assert!(decoded.payload.is_empty());
        }
    }

    #[test]
    fn rejects_invalid_magic_version_type_and_truncation() {
        let header = PacketHeader::control(
            PacketType::Heartbeat,
            1,
            0,
            0,
            DEFAULT_SAMPLE_RATE,
            DEFAULT_CHANNELS,
            false,
        );
        let mut wire = [0u8; HEADER_SIZE];
        encode_control(&header, &mut wire).unwrap();

        // Truncated
        assert_eq!(
            decode_packet(&wire[..10]),
            Err(ProtocolError::PacketTooShort {
                actual: 10,
                expected: HEADER_SIZE
            })
        );

        // Wrong magic
        let mut bad_magic = wire;
        bad_magic[0] = b'X';
        assert_eq!(
            decode_packet(&bad_magic),
            Err(ProtocolError::InvalidMagic(*b"XTMM"))
        );

        // Unsupported version
        let mut bad_ver = wire;
        bad_ver[4] = 99;
        assert_eq!(
            decode_packet(&bad_ver),
            Err(ProtocolError::UnsupportedVersion(99))
        );

        // Invalid packet type
        let mut bad_type = wire;
        bad_type[5] = 0x7F;
        assert_eq!(
            decode_packet(&bad_type),
            Err(ProtocolError::InvalidPacketType(0x7F))
        );
    }

    #[test]
    fn rejects_truncated_audio_payload_and_oversized_packets() {
        let samples = vec![100i16; 480];
        let header = PacketHeader::audio(1, 0, 0, 48_000, 1, 480, false);
        let mut wire = [0u8; MAX_PACKET_SIZE];
        let len = encode_audio_pcm16(&header, &samples, &mut wire).unwrap();

        // Truncated audio payload
        assert_eq!(
            decode_packet(&wire[..len - 2]),
            Err(ProtocolError::PayloadLengthMismatch {
                actual: 958,
                expected: 960
            })
        );

        // Trailing garbage bytes on control packet
        let mut oversized = vec![0u8; MAX_PACKET_SIZE + 1];
        assert_eq!(
            decode_packet(&oversized),
            Err(ProtocolError::PacketTooLarge {
                actual: MAX_PACKET_SIZE + 1,
                max: MAX_PACKET_SIZE
            })
        );
        oversized.truncate(HEADER_SIZE + 4);
        let hb = PacketHeader::control(PacketType::Heartbeat, 1, 0, 0, 48_000, 1, false);
        encode_control(&hb, &mut oversized[..HEADER_SIZE]).unwrap();
        assert_eq!(
            decode_packet(&oversized),
            Err(ProtocolError::PayloadLengthMismatch {
                actual: 4,
                expected: 0
            })
        );

        // Too many frame samples (> MTU)
        let too_big = PacketHeader::audio(1, 0, 0, 48_000, 1, 700, false);
        assert!(matches!(
            too_big.validate(),
            Err(ProtocolError::PacketTooLarge { .. })
        ));
    }

    #[test]
    fn pairing_packets_round_trip() {
        let client_id = [0x11u8; 16];
        let mac_id = [0x22u8; 16];
        let auth_token = [0x33u8; 16];
        let mut wire = [0u8; MAX_PACKET_SIZE];

        // 1. PairRequest
        let n = encode_pair_request(
            DEFAULT_SAMPLE_RATE,
            &client_id,
            &auth_token,
            "Galaxy S26 Ultra",
            &mut wire,
        )
        .unwrap();
        let pkt = decode_packet(&wire[..n]).unwrap();
        assert_eq!(pkt.header.packet_type, PacketType::PairRequest);
        let req = PairRequestPayload::decode(&pkt).unwrap();
        assert_eq!(req.client_id, client_id);
        assert_eq!(req.auth_token, auth_token);
        assert_eq!(req.device_name, "Galaxy S26 Ultra");

        // 2. PairPinRequired
        let n = encode_pair_pin_required(&client_id, 5, &mut wire).unwrap();
        let pkt = decode_packet(&wire[..n]).unwrap();
        let pin_req = PairPinRequiredPayload::decode(&pkt).unwrap();
        assert_eq!(pin_req.client_id, client_id);
        assert_eq!(pin_req.remaining_attempts, 5);

        // 3. PairPinSubmit
        let n = encode_pair_pin_submit(&client_id, b"0482", &mut wire).unwrap();
        let pkt = decode_packet(&wire[..n]).unwrap();
        let submit = PairPinSubmitPayload::decode(&pkt).unwrap();
        assert_eq!(submit.client_id, client_id);
        assert_eq!(&submit.pin, b"0482");

        // 4. PairPinInvalid
        let n = encode_pair_pin_invalid(&client_id, 4, &mut wire).unwrap();
        let pkt = decode_packet(&wire[..n]).unwrap();
        let invalid = PairPinInvalidPayload::decode(&pkt).unwrap();
        assert_eq!(invalid.client_id, client_id);
        assert_eq!(invalid.remaining_attempts, 4);

        // 5. PairApproved
        let n =
            encode_pair_approved(&client_id, &mac_id, &auth_token, 0xDEAD_BEEF, &mut wire).unwrap();
        let pkt = decode_packet(&wire[..n]).unwrap();
        let approved = PairApprovedPayload::decode(&pkt).unwrap();
        assert_eq!(approved.client_id, client_id);
        assert_eq!(approved.mac_id, mac_id);
        assert_eq!(approved.auth_token, auth_token);
        assert_eq!(approved.authorized_session_id, 0xDEAD_BEEF);

        // 6. PairRejected (all reasons)
        for reason in [
            PairRejectReason::CancelledByMac,
            PairRejectReason::Timeout,
            PairRejectReason::Revoked,
            PairRejectReason::TooManyAttempts,
        ] {
            let n = encode_pair_rejected(&client_id, reason, &mut wire).unwrap();
            let pkt = decode_packet(&wire[..n]).unwrap();
            let rejected = PairRejectedPayload::decode(&pkt).unwrap();
            assert_eq!(rejected.client_id, client_id);
            assert_eq!(rejected.reason, reason);
        }
    }

    #[test]
    fn pairing_utf8_name_truncation_is_boundary_safe() {
        // Korean Hangul characters are 3 bytes each in UTF-8.
        // 30 chars = 90 bytes -> must truncate cleanly to 21 chars = 63 bytes (<= 64).
        let long_korean = "갤럭시".repeat(10);
        assert_eq!(long_korean.len(), 90);
        let truncated = truncate_utf8_name(&long_korean);
        assert!(truncated.len() <= MAX_DEVICE_NAME_BYTES);
        assert_eq!(truncated.len(), 63);
        assert_eq!(truncated.chars().count(), 21);

        let mut wire = [0u8; MAX_PACKET_SIZE];
        let n = encode_pair_request(
            DEFAULT_SAMPLE_RATE,
            &[1u8; 16],
            &[0u8; 16],
            &long_korean,
            &mut wire,
        )
        .unwrap();
        let pkt = decode_packet(&wire[..n]).unwrap();
        let req = PairRequestPayload::decode(&pkt).unwrap();
        assert_eq!(req.device_name, truncated);
    }

    #[test]
    fn pairing_rejects_truncated_and_malformed_payloads() {
        let client_id = [0xAAu8; 16];
        let mut wire = [0u8; MAX_PACKET_SIZE];

        // Truncated PairRequest
        let n = encode_pair_request(48_000, &client_id, &[0u8; 16], "Pixel 10", &mut wire).unwrap();
        assert!(matches!(
            decode_packet(&wire[..n - 1]),
            Err(ProtocolError::PayloadLengthMismatch { .. })
        ));
        assert!(matches!(
            decode_packet(&wire[..HEADER_SIZE + 10]),
            Err(ProtocolError::PayloadLengthMismatch { .. })
        ));

        // Corrupt name_len > 64
        let mut bad_len = wire;
        bad_len[HEADER_SIZE + 32] = 65;
        assert!(matches!(
            decode_packet(&bad_len[..n]),
            Err(ProtocolError::InvalidNameLength {
                actual: 65,
                max: 64
            })
        ));

        // Corrupt UTF-8 bytes in device name
        let mut bad_utf8 = wire;
        bad_utf8[HEADER_SIZE + 33] = 0xFF;
        assert_eq!(
            decode_packet(&bad_utf8[..n]),
            Err(ProtocolError::InvalidUtf8)
        );

        // Non-digit PIN rejected both at encode and decode
        assert_eq!(
            encode_pair_pin_submit(&client_id, b"12a4", &mut wire),
            Err(ProtocolError::InvalidPin)
        );
        let n_pin = encode_pair_pin_submit(&client_id, b"1234", &mut wire).unwrap();
        let mut bad_pin = wire;
        bad_pin[HEADER_SIZE + 17] = b'X';
        assert_eq!(
            decode_packet(&bad_pin[..n_pin]),
            Err(ProtocolError::InvalidPin)
        );
        assert!(matches!(
            decode_packet(&wire[..n_pin - 1]),
            Err(ProtocolError::PayloadLengthMismatch { .. })
        ));

        // Invalid reject reason
        let n_rej = encode_pair_rejected(&client_id, PairRejectReason::Revoked, &mut wire).unwrap();
        let mut bad_rej = wire;
        bad_rej[HEADER_SIZE + 16] = 99;
        assert_eq!(
            decode_packet(&bad_rej[..n_rej]),
            Err(ProtocolError::InvalidRejectReason(99))
        );

        // Truncated PairApproved
        let n_app =
            encode_pair_approved(&client_id, &[2u8; 16], &[3u8; 16], 77, &mut wire).unwrap();
        assert!(matches!(
            decode_packet(&wire[..n_app - 4]),
            Err(ProtocolError::PayloadLengthMismatch { .. })
        ));
    }

    #[test]
    fn hex_and_constant_time_helpers_work() {
        let raw = [
            0x01, 0x23, 0x45, 0x67, 0x89, 0xab, 0xcd, 0xef, 0xfe, 0xdc, 0xba, 0x98, 0x76, 0x54,
            0x32, 0x10,
        ];
        let encoded = hex_encode_16(&raw);
        assert_eq!(encoded, "0123456789abcdeffedcba9876543210");
        assert_eq!(hex_decode_16(&encoded), Some(raw));
        assert_eq!(hex_decode_16(&encoded.to_uppercase()), Some(raw));
        assert_eq!(hex_decode_16("short"), None);
        assert_eq!(hex_decode_16("zzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzz"), None);

        assert!(constant_time_eq(&raw, &raw));
        let mut diff = raw;
        diff[15] ^= 0x01;
        assert!(!constant_time_eq(&raw, &diff));
    }
}
