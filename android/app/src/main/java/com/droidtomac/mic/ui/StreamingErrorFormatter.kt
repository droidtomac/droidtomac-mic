package com.droidtomac.mic.ui

import android.content.Context
import com.droidtomac.mic.R
import com.droidtomac.mic.model.StreamingError
import com.droidtomac.mic.nativebridge.NativeContract

object StreamingErrorFormatter {

    fun format(context: Context, error: StreamingError): String = when (error) {
        StreamingError.InvalidEndpoint ->
            context.getString(R.string.error_invalid_endpoint)

        StreamingError.MicPermissionRequired ->
            context.getString(R.string.error_mic_permission)

        is StreamingError.NativeLibraryLoadFailed ->
            if (!error.detail.isNullOrBlank()) {
                context.getString(R.string.error_native_library_load_fmt, error.detail)
            } else {
                context.getString(R.string.error_native_library_load)
            }

        StreamingError.NativeHandleAllocFailed ->
            context.getString(R.string.error_native_handle_alloc)

        is StreamingError.ConnectFailed ->
            context.getString(
                R.string.error_connect_failed_fmt,
                describeNativeError(context, error.nativeErrorCode),
            )

        StreamingError.PairingCancelled ->
            context.getString(R.string.error_pairing_cancelled)

        StreamingError.PairingTooManyAttempts ->
            context.getString(R.string.error_pairing_too_many_attempts)

        StreamingError.PairingTimedOut ->
            context.getString(R.string.error_pairing_timed_out)

        StreamingError.PairingRevoked ->
            context.getString(R.string.error_pairing_revoked)

        StreamingError.MacDisconnected ->
            context.getString(R.string.error_mac_disconnected)

        is StreamingError.MicrophoneInitFailed ->
            if (!error.detail.isNullOrBlank()) {
                context.getString(R.string.error_mic_open_failed_fmt, error.detail)
            } else {
                context.getString(R.string.error_mic_open_failed)
            }

        is StreamingError.AudioCaptureReadError ->
            context.getString(R.string.error_audio_read_fmt, error.errorCode)

        is StreamingError.AudioCaptureFailed ->
            if (!error.detail.isNullOrBlank()) {
                context.getString(R.string.error_audio_capture_failed_fmt, error.detail)
            } else {
                context.getString(R.string.error_audio_capture_failed)
            }
    }

    private fun describeNativeError(context: Context, code: Int): String = when (code) {
        NativeContract.ERR_INVALID_HANDLE -> context.getString(R.string.error_native_invalid_handle)
        NativeContract.ERR_INVALID_ARG -> context.getString(R.string.error_native_invalid_arg)
        NativeContract.ERR_NOT_CONNECTED -> context.getString(R.string.error_native_not_connected)
        NativeContract.ERR_NETWORK -> context.getString(R.string.error_native_network)
        NativeContract.ERR_INTERNAL -> context.getString(R.string.error_native_internal)
        NativeContract.ERR_REVOKED -> context.getString(R.string.error_pairing_revoked)
        NativeContract.ERR_PEER_DISCONNECTED -> context.getString(R.string.error_mac_disconnected)
        else -> context.getString(R.string.error_native_unknown_fmt, code)
    }
}
