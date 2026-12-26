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
 * Live Telemetry Snapshot
 * ========================================================================= */
typedef struct DroidToMacStats {
    uint32_t state;              /* DroidToMacState */
    uint16_t bound_port;         /* Bound UDP port (0 if stopped) */
    uint8_t  muted;              /* 0 = unmuted, 1 = muted */
    uint8_t  _pad0;
    float    gain;               /* Linear gain multiplier [0.0, 4.0] */
    float    rms;                /* Output RMS level [0.0, 1.0] */
    float    peak;               /* Output Peak level [0.0, 1.0] */
    float    rms_dbfs;           /* Output RMS in dBFS [-96.0, 0.0] */
    float    peak_dbfs;          /* Output Peak in dBFS [-96.0, 0.0] */
    uint64_t packets_received;
    uint64_t packets_lost;
    uint64_t packets_reordered;
    uint64_t audio_underruns;
    float    jitter_ms;          /* Measured RFC 3550 arrival jitter (ms) */
    float    buffer_ms;          /* Current ring buffer fill (ms) */
    float    target_buffer_ms;   /* Adaptive target buffer depth (ms) */
    int32_t  drift_ppm;          /* Clock drift compensation (ppm) */
    uint32_t output_sample_rate; /* Active CoreAudio output rate (Hz) */
    uint16_t output_channels;    /* Active CoreAudio output channel count */
    uint16_t _pad1;
    char     active_device[128]; /* NUL-terminated UTF-8 active output name */
    char     peer_addr[64];      /* NUL-terminated UTF-8 "ip:port" or "" */
    char     last_error[256];    /* NUL-terminated UTF-8 last error or "" */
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
