/*
 * Copyright (C) 2026 DevEmperor (Dictate)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package dev.patrickgold.florisboard.dictate.audio

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.resume

/**
 * Routes audio capture through a connected Bluetooth (SCO) microphone, mirroring the legacy Dictate
 * behaviour but split out into a small, self-contained helper.
 *
 * Two code paths depending on the platform:
 *  - API 31+ uses the modern, synchronous [AudioManager.setCommunicationDevice].
 *  - API 26–30 uses the deprecated `startBluetoothSco()` and waits for the SCO-connected broadcast
 *    (with a short timeout) before the recorder is started, so we don't capture silence.
 *
 * [activate] returns true only if recording is actually routed to a Bluetooth mic; in that case the
 * caller should record from [MediaRecorder.AudioSource.VOICE_COMMUNICATION]. On false (no device,
 * timeout, error) the caller falls back to the local mic. [deactivate] must always be called once
 * recording ends, regardless of the [activate] result.
 */
class BluetoothMicRouter(context: Context) {

    private val appContext = context.applicationContext
    private val am = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private var activated = false

    /** Whether a Bluetooth SCO input device is currently present and usable. */
    fun isAvailable(): Boolean {
        if (!am.isBluetoothScoAvailableOffCall) return false
        return runCatching {
            am.getDevices(AudioManager.GET_DEVICES_INPUTS).any {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
            }
        }.getOrDefault(false)
    }

    /** Attempts to route capture to the Bluetooth mic. Returns true if it is now active. */
    suspend fun activate(): Boolean {
        if (!isAvailable()) return false
        activated = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                activateModern()
            } else {
                activateLegacy()
            }
        } catch (c: CancellationException) {
            // Cancelled while waiting for the headset (the user closed the popup, say): the route was
            // already requested, and [deactivate] only undoes what is marked active. Left alone, the phone
            // stayed in call audio with the headset's microphone open after the dictation was gone.
            activated = true
            deactivate()
            throw c
        }
        return activated
    }

    /** Stops Bluetooth routing if it was activated. Safe to call unconditionally. */
    fun deactivate() {
        if (!activated) return
        activated = false
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                am.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                am.stopBluetoothSco()
            }
        }
    }

    /**
     * API 31+. [AudioManager.setCommunicationDevice] only *requests* the route: the call returns at once,
     * while the headset may still need a second or two to switch from music (A2DP) to the call profile
     * (HFP/SCO). A recorder started in that gap captures silence, which is what made the first dictation
     * through SwiftKey's mic come back empty while the second, with the link still warm, worked
     * (diagnostics log 2026-12-01: capture after 261 ms vs. 75 ms, first transcript empty).
     *
     * So when the headset was not already the communication device, wait for the SCO link to report
     * CONNECTED (the same broadcast the legacy path waits for; the platform still sends it for this API),
     * up to [SCO_TIMEOUT_MS]. On a timeout the route stays requested and recording starts anyway, as
     * before. [lastWaitMs] says how long it took, for the diagnostics log.
     */
    private suspend fun activateModern(): Boolean {
        val device = am.availableCommunicationDevices.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        } ?: return false
        lastDeviceName = device.productName?.toString().orEmpty()
        lastWaitMs = 0L
        val alreadyRouted = runCatching { am.communicationDevice?.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
            .getOrDefault(false)
        if (alreadyRouted) return runCatching { am.setCommunicationDevice(device) }.getOrDefault(false)

        val startedMs = System.currentTimeMillis()
        var connected = false
        val requested = try {
            withTimeout(SCO_TIMEOUT_MS) {
                suspendCancellableCoroutine { cont ->
                    val receiver = object : BroadcastReceiver() {
                        override fun onReceive(context: Context, intent: Intent) {
                            // The sticky copy delivered on registering describes an earlier link, not ours.
                            if (isInitialStickyBroadcast) return
                            val state = intent.getIntExtra(
                                AudioManager.EXTRA_SCO_AUDIO_STATE,
                                AudioManager.SCO_AUDIO_STATE_ERROR,
                            )
                            if (state == AudioManager.SCO_AUDIO_STATE_CONNECTED && cont.isActive) {
                                runCatching { appContext.unregisterReceiver(this) }
                                connected = true
                                cont.resume(true)
                            }
                        }
                    }
                    val filter = IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        appContext.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
                    } else {
                        appContext.registerReceiver(receiver, filter)
                    }
                    cont.invokeOnCancellation {
                        runCatching { appContext.unregisterReceiver(receiver) }
                    }
                    // Registered first, so a link that comes up right away is not missed.
                    val ok = runCatching { am.setCommunicationDevice(device) }.getOrDefault(false)
                    if (!ok && cont.isActive) {
                        runCatching { appContext.unregisterReceiver(receiver) }
                        cont.resume(false)
                    }
                }
            }
        } catch (_: TimeoutCancellationException) {
            true // requested, just not confirmed in time: record anyway, as before this wait existed
        }
        lastWaitMs = System.currentTimeMillis() - startedMs
        lastConfirmed = connected
        return requested
    }

    /** How long the last [activate] waited for the headset's microphone, and whether it confirmed. */
    var lastWaitMs: Long = 0L
        private set
    var lastConfirmed: Boolean = true
        private set

    /** The name of the Bluetooth device the microphone was routed to (e.g. "Galaxy Buds"), for the log. */
    var lastDeviceName: String = ""
        private set

    @Suppress("DEPRECATION")
    private suspend fun activateLegacy(): Boolean {
        if (am.isBluetoothScoOn) return true
        return try {
            withTimeout(SCO_TIMEOUT_MS) {
                suspendCancellableCoroutine { cont ->
                    val receiver = object : BroadcastReceiver() {
                        override fun onReceive(context: Context, intent: Intent) {
                            val state = intent.getIntExtra(
                                AudioManager.EXTRA_SCO_AUDIO_STATE,
                                AudioManager.SCO_AUDIO_STATE_ERROR,
                            )
                            if (state == AudioManager.SCO_AUDIO_STATE_CONNECTED && cont.isActive) {
                                runCatching { appContext.unregisterReceiver(this) }
                                cont.resume(true)
                            }
                        }
                    }
                    val filter = IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        appContext.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
                    } else {
                        appContext.registerReceiver(receiver, filter)
                    }
                    cont.invokeOnCancellation {
                        runCatching { appContext.unregisterReceiver(receiver) }
                    }
                    am.startBluetoothSco()
                }
            }
        } catch (_: TimeoutCancellationException) {
            runCatching { am.stopBluetoothSco() }
            false
        }
    }

    companion object {
        private const val SCO_TIMEOUT_MS = 3000L
    }
}
