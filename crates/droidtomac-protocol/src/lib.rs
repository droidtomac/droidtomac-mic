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
}

impl PacketType {
    /// Convert a wire byte into a [`PacketType`].
    pub fn from_u8(value: u8) -> Option<Self> {
        match value {
            1 => Some(Self::Audio),
            2 => Some(Self::Heartbeat),
            3 => Some(Self::ControlAck),
            4 => Some(Self::Disconnect),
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

    /// Expected payload byte length described by this header.
    #[inline]
    pub fn expected_payload_bytes(&self) -> usize {
        match self.packet_type {
            PacketType::Audio => self.total_samples() * 2,
            PacketType::Heartbeat | PacketType::ControlAck | PacketType::Disconnect => 0,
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
            PacketType::Heartbeat | PacketType::ControlAck | PacketType::Disconnect => {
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

/// Encode a control packet (`Heartbeat`, `ControlAck`, or `Disconnect`) into `out` without allocating.
/// Returns [`HEADER_SIZE`].
pub fn encode_control(header: &PacketHeader, out: &mut [u8]) -> Result<usize, ProtocolError> {
    if header.packet_type == PacketType::Audio {
        return Err(ProtocolError::InvalidPacketType(header.packet_type as u8));
    }
    header.encode(out)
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
    let expected_payload = header.expected_payload_bytes();
    if payload.len() != expected_payload {
        return Err(ProtocolError::PayloadLengthMismatch {
            actual: payload.len(),
            expected: expected_payload,
        });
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
        assert_eq!(written, HEADER_SIZE + usize::from(DEFAULT_FRAME_SAMPLES) * 2);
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
}
