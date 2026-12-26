#ifndef DROIDTOMAC_MACOS_H
#define DROIDTOMAC_MACOS_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/* =========================================================================
 * Status Codes
 * ========================================================================= */
#define DROIDTOMAC_OK                   0
#define DROIDTOMAC_ERR_NULL_PTR        -1
#define DROIDTOMAC_ERR_INVALID_ARG     -2
#define DROIDTOMAC_ERR_ALREADY_RUNNING -3
#define DROIDTOMAC_ERR_NO_BLACKHOLE    -4
#define DROIDTOMAC_ERR_DEVICE_NOT_FOUND -5
#define DROIDTOMAC_ERR_AUDIO_INIT      -6
#define DROIDTOMAC_ERR_NETWORK         -7
#define DROIDTOMAC_ERR_INTERNAL        -8

/* =========================================================================
 * Receiver State Enum
 * ========================================================================= */
typedef enum DroidToMacState {
    DROIDTOMAC_STATE_IDLE      = 0,
    DROIDTOMAC_STATE_LISTENING = 1,
    DROIDTOMAC_STATE_CONNECTED = 2,
    DROIDTOMAC_STATE_ERROR     = 3
} DroidToMacState;

/* =========================================================================
 * Opaque Engine Handle
 * ========================================================================= */
typedef struct DroidToMacHandle DroidToMacHandle;

/* =========================================================================
 * Output Device Enumeration
 * ========================================================================= */
typedef struct DroidToMacDeviceInfo {
    char name[128];
    bool is_blackhole;
    bool is_default;
} DroidToMacDeviceInfo;

typedef struct DroidToMacDeviceList {
    DroidToMacDeviceInfo *devices;
    size_t count;
} DroidToMacDeviceList;

/* =========================================================================
 * Pairing & Trusted Device Descriptors
 * ========================================================================= */
typedef struct DroidToMacPendingPairPin {
    char     client_id_hex[33];  /* NUL-terminated 32-char lowercase hex UUID */
    char     device_name[65];    /* NUL-terminated UTF-8 device name (<= 64 bytes) */
    char     peer_addr[64];      /* NUL-terminated UTF-8 "ip:port" */
    char     pin_code[5];        /* NUL-terminated 4 ASCII digits, e.g. "4829" */
    uint8_t  remaining_attempts; /* Remaining PIN verification attempts (1..=5) */
    uint32_t expires_in_secs;    /* Remaining seconds until PIN expires (0..=60) */
} DroidToMacPendingPairPin;

typedef struct DroidToMacTrustedDevice {
    char client_id_hex[33];      /* NUL-terminated 32-char lowercase hex UUID */
    char auth_token_hex[33];     /* NUL-terminated 32-char lowercase hex secret */
    char device_name[65];        /* NUL-terminated UTF-8 device name (<= 64 bytes) */
} DroidToMacTrustedDevice;

/* =========================================================================
 * Live Telemetry Snapshot
 * ========================================================================= */
typedef struct DroidToMacStats {
    uint32_t state;                      /* DroidToMacState */
    uint16_t bound_port;                 /* Bound UDP port (0 if stopped) */
    uint8_t  muted;                      /* 0 = unmuted, 1 = muted */
    uint8_t  _pad0;
    float    gain;                       /* Linear gain multiplier [0.0, 4.0] */
    float    rms;                        /* Output RMS level [0.0, 1.0] */
    float    peak;                       /* Output Peak level [0.0, 1.0] */
    float    rms_dbfs;                   /* Output RMS in dBFS [-96.0, 0.0] */
    float    peak_dbfs;                  /* Output Peak in dBFS [-96.0, 0.0] */
    uint64_t packets_received;
    uint64_t packets_lost;
    uint64_t packets_reordered;
    uint64_t audio_underruns;
    uint64_t rejected_untrusted_packets; /* Dropped unauthorized Audio/Heartbeat packets */
    float    jitter_ms;                  /* Measured RFC 3550 arrival jitter (ms) */
    float    buffer_ms;                  /* Current ring buffer fill (ms) */
    float    target_buffer_ms;           /* Adaptive target buffer depth (ms) */
    int32_t  drift_ppm;                  /* Clock drift compensation (ppm) */
    uint32_t output_sample_rate;         /* Active CoreAudio output rate (Hz) */
    uint16_t output_channels;            /* Active CoreAudio output channel count */
    uint16_t _pad1;
    char     active_device[128];         /* NUL-terminated UTF-8 active output name */
    char     peer_addr[64];              /* NUL-terminated UTF-8 "ip:port" or "" */
    char     peer_name[65];              /* NUL-terminated UTF-8 connected phone name or "" */
    char     last_error[256];            /* NUL-terminated UTF-8 last error or "" */
} DroidToMacStats;

/* =========================================================================
 * Lifecycle Functions
 * ========================================================================= */

/**
 * Create a new DroidToMac Mic macOS receiver engine handle.
 * Returns NULL on allocation or thread-spawn failure.
 */
DroidToMacHandle *droidtomac_create(void);

/**
 * Stop and destroy a handle created by droidtomac_create().
 * Safe to call with NULL.
 */
void droidtomac_destroy(DroidToMacHandle *handle);

/**
 * Start listening on UDP `port` (pass 0 for an OS-assigned ephemeral port)
 * and routing received audio to `device_name_utf8`.
 *
 * When `device_name_utf8` is NULL or empty, DroidToMac Mic strictly selects
 * "BlackHole 2ch" (or any "BlackHole" device) and NEVER falls back to
 * built-in speakers; returns DROIDTOMAC_ERR_NO_BLACKHOLE if unavailable.
 */
int32_t droidtomac_start(
    DroidToMacHandle *handle,
    uint16_t port,
    const char *device_name_utf8
);

/**
 * Stop UDP reception and close the CoreAudio output stream.
 */
int32_t droidtomac_stop(DroidToMacHandle *handle);

/**
 * Return the actual bound UDP port (0 if not running or handle is NULL).
 * Use this port when publishing the `_droidtomac._udp.` Bonjour service.
 */
uint16_t droidtomac_get_bound_port(const DroidToMacHandle *handle);

/* =========================================================================
 * Real-Time Controls
 * ========================================================================= */

/**
 * Smoothly mute or unmute audio output (click-free 5 ms ramp).
 */
int32_t droidtomac_set_mute(DroidToMacHandle *handle, bool muted);

/**
 * Set linear gain multiplier (clamped to [0.0, 4.0], smoothed with soft clipping).
 * Returns DROIDTOMAC_ERR_INVALID_ARG if gain is negative or NaN/Inf.
 */
int32_t droidtomac_set_gain(DroidToMacHandle *handle, float gain);

/**
 * Select the CoreAudio output device by UTF-8 name (NULL or empty = BlackHole 2ch).
 * If already running, hot-swaps the audio output stream without dropping UDP.
 */
int32_t droidtomac_set_output_device(
    DroidToMacHandle *handle,
    const char *device_name_utf8
);

/* =========================================================================
 * Trusted Pairing & 4-Digit PIN Verification
 * ========================================================================= */

/**
 * Set this Mac's stable 128-bit identity (32-char hex string, non-zero).
 * Swift should persist a generated UUID in UserDefaults, pass it here, and
 * advertise the same hex string in the Bonjour TXT record `id=<mac_id_hex>`.
 */
int32_t droidtomac_set_mac_id(
    DroidToMacHandle *handle,
    const char *mac_id_hex
);

/**
 * Read the active 32-char lowercase hex Mac ID into `out_hex_buf`.
 * `out_buf_len` must be at least 33 bytes (32 hex chars + NUL).
 */
int32_t droidtomac_get_mac_id(
    const DroidToMacHandle *handle,
    char *out_hex_buf,
    size_t out_buf_len
);

/**
 * Register or update a trusted Android device so it can reconnect with zero PIN prompt.
 * `client_id_hex` and `auth_token_hex` must be 32-char non-zero hex strings.
 */
int32_t droidtomac_add_trusted_device(
    DroidToMacHandle *handle,
    const char *client_id_hex,
    const char *auth_token_hex,
    const char *device_name_utf8
);

/**
 * Revoke trust for `client_id_hex` (32-char hex string).
 * If that device is currently streaming, immediately terminates its session,
 * sends PairRejected(revoked), and fades audio output to silence.
 */
int32_t droidtomac_remove_trusted_device(
    DroidToMacHandle *handle,
    const char *client_id_hex
);

/**
 * Poll for an active 4-digit PIN pairing request to display on the Mac UI.
 *
 * Returns:
 *   1 if an active (unexpired) pending PIN exists and was written to `out_pending`
 *   0 if there is no active pending PIN (`out_pending` is zeroed)
 *  <0 on error (DROIDTOMAC_ERR_NULL_PTR / DROIDTOMAC_ERR_INTERNAL)
 */
int32_t droidtomac_get_pending_pair_pin(
    const DroidToMacHandle *handle,
    DroidToMacPendingPairPin *out_pending
);

/**
 * Cancel an active pending 4-digit PIN pairing challenge from the Mac UI.
 * Sends PairRejected(cancelled_by_mac) to the waiting Android device.
 *
 * If `client_id_hex` is non-NULL and non-empty, cancels only if it matches the
 * active pending challenge. Pass NULL or "" to cancel any active challenge.
 */
int32_t droidtomac_cancel_pair_request(
    DroidToMacHandle *handle,
    const char *client_id_hex
);

/**
 * Pop the next newly PIN-paired trusted device from the engine's FIFO queue so
 * the macOS app can persist `(client_id_hex, auth_token_hex, device_name)` to UserDefaults.
 *
 * Returns:
 *   1 if a newly trusted device was popped into `out_device`
 *   0 if the queue is empty (`out_device` is zeroed)
 *  <0 on error
 */
int32_t droidtomac_pop_newly_trusted_device(
    DroidToMacHandle *handle,
    DroidToMacTrustedDevice *out_device
);

/**
 * Copy the currently connected device's UTF-8 display name into `out_buf`
 * (writes "" when not connected). Also available in `DroidToMacStats.peer_name`.
 */
int32_t droidtomac_get_connected_device_name(
    const DroidToMacHandle *handle,
    char *out_buf,
    size_t out_len
);

/* =========================================================================
 * Device Discovery & Telemetry
 * ========================================================================= */

/**
 * Enumerate available CoreAudio output devices.
 * Always pair a successful call with droidtomac_free_device_list().
 */
int32_t droidtomac_list_output_devices(DroidToMacDeviceList *out_list);

/**
 * Release memory allocated by droidtomac_list_output_devices().
 */
void droidtomac_free_device_list(DroidToMacDeviceList *list);

/**
 * Populate `out_stats` with a live telemetry snapshot.
 */
int32_t droidtomac_get_stats(
    const DroidToMacHandle *handle,
    DroidToMacStats *out_stats
);

#ifdef __cplusplus
}
#endif

#endif /* DROIDTOMAC_MACOS_H */
