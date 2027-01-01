// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaRouter
import android.media.Spatializer
import android.os.Build
import android.os.Handler
import androidx.annotation.OptIn
import androidx.annotation.RequiresApi
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.lang.ref.WeakReference
import java.util.Locale
import java.util.WeakHashMap

internal data class AudioOutputCapabilities(
    val channels: Int = 2,
    val routeSignature: String = "",
    val spatializerAvailable: Boolean = false,
    val spatializerEnabled: Boolean = false,
    val spatializerImmersiveAudioLevel: Int = 0,
    val spatializerSupportsStereo: Boolean = false,
    val spatializerSupportsMultichannel: Boolean = false,
    val spatializerSupportsEightChannel: Boolean = false,
) {
    private val spatializerActive: Boolean
        get() = spatializerAvailable && spatializerEnabled && spatializerImmersiveAudioLevel > 0

    /** API-specific stream modes are offered only when the active route can spatialize those formats. */
    val spatialTypes: List<String> get() = if (!spatializerActive) emptyList() else buildList {
        if (spatializerSupportsEightChannel) add("c512")
        if (spatializerSupportsMultichannel) add("c51")
        if (channels >= 2 && spatializerSupportsStereo) addAll(listOf("ste2", "ste", "aac2", "aac"))
    }
}

internal class PlaybackOutputSnapshot internal constructor(
    val capabilities: AudioOutputCapabilities,
    private val formatProbe: ((AudioSpecification) -> Boolean)?,
    val generation: Long,
) {
    fun canBeSpatialized(specification: AudioSpecification?): Boolean {
        val spec = specification ?: return false
        return try {
            formatProbe?.invoke(spec) == true
        } catch (_: Exception) {
            false
        }
    }
}

/**
 * Checks the technical compatibility of an already-identified spatial resource. The caller must
 * separately require spatial metadata (AudioQuality.Spatial); a high channel count alone is not
 * evidence that a resource contains spatial audio.
 */
internal fun isSpatialAudioCompatible(
    output: AudioOutputCapabilities,
    specification: AudioSpecification?,
    apiLevel: Int = Build.VERSION.SDK_INT,
    formatCanBeSpatialized: Boolean = PlaybackOutput.canBeSpatialized(specification),
    decoderSupported: Boolean = specification?.hasDecoder() == true,
) : Boolean {
    if (apiLevel < Build.VERSION_CODES.S_V2) return false
    if (!output.spatializerAvailable || !output.spatializerEnabled || output.spatializerImmersiveAudioLevel <= 0) return false
    val spec = specification ?: return false
    if (spec.channels !in 1..8) return false
    if (!formatCanBeSpatialized || !decoderSupported) return false
    // The active platform Spatializer can render multichannel formats to stereo routes;
    // its format-specific result is authoritative, not a raw source/output channel comparison.
    return true
}

/** Applies the technical policy only to resources explicitly identified as spatial by metadata. */
internal fun isSpatialResourceCompatible(
    quality: AudioQuality?,
    output: AudioOutputCapabilities,
    specification: AudioSpecification?,
    apiLevel: Int = Build.VERSION.SDK_INT,
    formatCanBeSpatialized: Boolean = PlaybackOutput.canBeSpatialized(specification),
    decoderSupported: Boolean = specification?.hasDecoder() == true,
): Boolean = quality == AudioQuality.Spatial && isSpatialAudioCompatible(
    output = output,
    specification = specification,
    apiLevel = apiLevel,
    formatCanBeSpatialized = formatCanBeSpatialized,
    decoderSupported = decoderSupported,
)

internal enum class PlaybackDeviceKind { Local, Headphones, AirPods, AirPodsPro, AirPodsMax, Usb, Speaker, Display }

internal data class PlaybackDevice(val name: String, val kind: PlaybackDeviceKind)

internal fun playbackDevice(type: Int, product: String): PlaybackDevice {
    val name = product.trim()
    val key = name.lowercase(Locale.ROOT).filter(Char::isLetterOrDigit)
    val kind = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BUILTIN_EARPIECE, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE -> PlaybackDeviceKind.Local
        AudioDeviceInfo.TYPE_HDMI, AudioDeviceInfo.TYPE_HDMI_ARC, AudioDeviceInfo.TYPE_HDMI_EARC -> PlaybackDeviceKind.Display
        AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_ACCESSORY -> PlaybackDeviceKind.Usb
        AudioDeviceInfo.TYPE_USB_HEADSET -> if ("dac" in key) PlaybackDeviceKind.Usb else PlaybackDeviceKind.Headphones
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_HEARING_AID -> PlaybackDeviceKind.Headphones
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET -> when {
            "airpodsmax" in key -> PlaybackDeviceKind.AirPodsMax
            "airpodspro" in key -> PlaybackDeviceKind.AirPodsPro
            "airpods" in key -> PlaybackDeviceKind.AirPods
            listOf("speaker", "homepod", "音箱", "soundbar", "jblcharge", "jblflip").any(key::contains) -> PlaybackDeviceKind.Speaker
            else -> PlaybackDeviceKind.Headphones
        }
        else -> PlaybackDeviceKind.Speaker
    }
    val fallback = when (kind) {
        PlaybackDeviceKind.Local -> Build.MODEL.orEmpty().ifBlank { "本机" }
        PlaybackDeviceKind.Usb -> "USB 音频设备"
        PlaybackDeviceKind.Headphones -> if (type in setOf(AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET)) "有线耳机" else "蓝牙耳机"
        PlaybackDeviceKind.Display -> "HDMI"
        else -> "外部扬声器"
    }
    return PlaybackDevice(if (kind == PlaybackDeviceKind.Local) fallback else name.ifEmpty { fallback }, kind)
}

@Suppress("DEPRECATION")
private val MediaRouter.RouteInfo.compatDeviceType: Int?
    get() = if (Build.VERSION.SDK_INT >= 24) deviceType else null

@Suppress("DEPRECATION")
internal fun legacyPlaybackDevice(deviceType: Int?, name: String): PlaybackDevice = when (deviceType) {
    MediaRouter.RouteInfo.DEVICE_TYPE_BLUETOOTH -> playbackDevice(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, name)
    MediaRouter.RouteInfo.DEVICE_TYPE_TV -> playbackDevice(AudioDeviceInfo.TYPE_HDMI, name)
    else -> PlaybackDevice(name, PlaybackDeviceKind.Speaker)
}

@Suppress("DEPRECATION")
internal object PlaybackOutput {
    private val state = MutableStateFlow(AudioOutputCapabilities())
    val updates = state.asStateFlow()
    val current get() = state.value
    private val output = MutableStateFlow(listOf(playbackDevice(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, "")))
    val devices = output.asStateFlow()
    @Volatile private var formatSpatializationProbe: ((AudioSpecification) -> Boolean)? = null
    private var routeGeneration = 0L

    @Synchronized
    fun snapshot(): PlaybackOutputSnapshot = PlaybackOutputSnapshot(state.value, formatSpatializationProbe, routeGeneration)

    /** Uses the currently routed platform Spatializer, not a channel-count heuristic. */
    fun canBeSpatialized(specification: AudioSpecification?): Boolean {
        val spec = specification ?: return false
        return try {
            formatSpatializationProbe?.invoke(spec) == true
        } catch (_: Exception) {
            false
        }
    }

    @Synchronized
    fun update(
        devices: List<AudioDeviceInfo>,
        remote: PlaybackDevice? = null,
        spatializerAvailable: Boolean = false,
        spatializerEnabled: Boolean = false,
        immersiveAudioLevel: Int = 0,
        stereoSpatializationSupported: Boolean = false,
        multichannelSpatializationSupported: Boolean = false,
        eightChannelSpatializationSupported: Boolean = false,
        formatProbe: ((AudioSpecification) -> Boolean)? = null,
    ) {
        val channels = devices.minOfOrNull { device ->
            maxOf(device.channelCounts.maxOrNull() ?: 0, device.channelMasks.maxOfOrNull(Integer::bitCount) ?: 0,
                device.channelIndexMasks.maxOfOrNull(Integer::bitCount) ?: 0).takeIf { it > 0 } ?: 2
        } ?: 2
        val nextState = AudioOutputCapabilities(
            channels = channels,
            routeSignature = devices.map { "${it.id}:${it.type}" }.sorted().joinToString("|")
                .ifEmpty { remote?.let { "remote:${it.kind}:${it.name}" } ?: "default" },
            spatializerAvailable = spatializerAvailable,
            spatializerEnabled = spatializerEnabled,
            spatializerImmersiveAudioLevel = immersiveAudioLevel,
            spatializerSupportsStereo = stereoSpatializationSupported,
            spatializerSupportsMultichannel = multichannelSpatializationSupported,
            spatializerSupportsEightChannel = eightChannelSpatializationSupported,
        )
        val nextOutput = devices.map { playbackDevice(it.type, it.productName.toString()) }.distinct()
            .ifEmpty { listOf(remote ?: playbackDevice(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, "")) }
        formatSpatializationProbe = formatProbe
        val changed = nextState != state.value || nextOutput != output.value
        if (changed) routeGeneration += 1L
        state.value = nextState
        output.value = nextOutput
    }
}

@Suppress("DEPRECATION")
internal class PlaybackRouteMonitor(context: Context, private val handler: Handler) {
    private val vehicle = (context.applicationContext as? CodaApplication)?.vehicle
    private val manager = context.getSystemService(AudioManager::class.java)
    private val router = context.getSystemService(MediaRouter::class.java)
    private val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
    private var track: AudioTrack? = null
    private val decks = WeakHashMap<MixBus, WeakReference<AudioTrack>>()
    private var confirmed = emptyList<AudioDeviceInfo>()
    // The device callback can precede AudioTrack's routing update. Do not re-authorize
    // a just-removed port while its stale handle is still returned by getRoutedDevice().
    private var activePort: Int? = null
    private var removedPort: Int? = null
    private var selectedRouteKey: String? = null
    private data class SpatializerProbeKey(
        val routeSignature: String,
        val available: Boolean,
        val enabled: Boolean,
        val immersiveLevel: Int,
    )
    private var cachedSpatializerKey: SpatializerProbeKey? = null
    private var cachedSpatializerState: SpatializerState? = null
    private data class SpatializerState(
        val available: Boolean = false,
        val enabled: Boolean = false,
        val immersiveLevel: Int = 0,
        val stereoSupported: Boolean = false,
        val multichannelSupported: Boolean = false,
        val eightChannelSupported: Boolean = false,
        val formatProbe: ((AudioSpecification) -> Boolean)? = null,
    )

    private var spatializerStateListener: Any? = null
    @Volatile private var closed = false
    private val listener = AudioTrack.OnRoutingChangedListener { routing ->
        if (routing == track) refresh()
    }
    private val devices = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            if (addedDevices.any { it.id == removedPort }) removedPort = null
            invalidateSpatializerCache()
            refresh()
        }
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            if (closed) return
            val removed = removedDevices.map(AudioDeviceInfo::getId).toSet()
            if (activePort in removed) removedPort = activePort
            confirmed = confirmed.filter { it.id !in removed }
            BluetoothLyrics.removed(removed)
            invalidateSpatializerCache()
            refresh()
        }
    }
    private val legacy = object : MediaRouter.SimpleCallback() {
        override fun onRouteSelected(router: MediaRouter, type: Int, info: MediaRouter.RouteInfo) {
            confirmed = emptyList()
            selectedRouteKey = routeKey(router, info)
            invalidateSpatializerCache()
            refresh()
        }
        override fun onRouteUnselected(router: MediaRouter, type: Int, info: MediaRouter.RouteInfo) {
            confirmed = emptyList()
            selectedRouteKey = null
            invalidateSpatializerCache()
            refresh()
        }
        override fun onRouteChanged(router: MediaRouter, info: MediaRouter.RouteInfo) {
            val selected = runCatching { router.getSelectedRoute(MediaRouter.ROUTE_TYPE_LIVE_AUDIO) }.getOrNull()
            if (selected != info) return
            val nextKey = routeKey(router, info)
            // MediaRouter fires onRouteChanged for every media volume step; ignore volume-only updates.
            if (nextKey == selectedRouteKey) return
            selectedRouteKey = nextKey
            invalidateSpatializerCache()
            refresh()
        }
    }

    init {
        manager?.registerAudioDeviceCallback(devices, handler)
        router?.addCallback(MediaRouter.ROUTE_TYPE_LIVE_AUDIO, legacy)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S_V2) registerSpatializerStateListener()
        refresh()
    }

    fun observe(audioTrack: AudioTrack, bus: MixBus) {
        handler.post {
            if (closed) return@post
            decks[bus] = WeakReference(audioTrack)
            // A prepared AutoMix deck must not take over the audible deck's routing.
            if (bus.primary) promote(bus)
        }
    }

    fun promote(bus: MixBus) {
        val audioTrack = decks[bus]?.get()
        if (closed || track == audioTrack) return
        track?.removeOnRoutingChangedListener(listener)
        confirmed = emptyList()
        track = audioTrack
        audioTrack?.addOnRoutingChangedListener(listener, handler)
        refresh()
    }

    fun refresh() {
        if (closed) return
        val reported = try {
            if (Build.VERSION.SDK_INT >= 36) track?.routedDevices.orEmpty() else listOfNotNull(track?.routedDevice)
        } catch (_: Exception) {
            emptyList()
        }
        // Neither AudioManager's prospective route nor a cached route proves where this
        // AudioTrack is playing. Fail closed on missing, removed or simultaneous outputs.
        val routed = if (removedPort != null && reported.any { it.id == removedPort }) emptyList() else reported
        val port = routed.singleOrNull()
        if (activePort != port?.id && CodaLogger.enabled()) {
            val routeEvent = if (port == null) {
                if (routed.isEmpty()) "route.end" else "route.multiple"
            } else when (port.type) {
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BUILTIN_EARPIECE,
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE -> "route.local"
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET -> "route.wired"
                AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_ACCESSORY,
                AudioDeviceInfo.TYPE_USB_HEADSET -> "route.usb"
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER,
                AudioDeviceInfo.TYPE_HEARING_AID -> "route.bluetooth"
                AudioDeviceInfo.TYPE_HDMI, AudioDeviceInfo.TYPE_HDMI_ARC, AudioDeviceInfo.TYPE_HDMI_EARC -> "route.hdmi"
                else -> "route.external"
            }
            CodaLogger.event(LogModule.DEVICE, routeEvent)
        }
        activePort = port?.id
        BluetoothLyrics.routedTo(routed)
        vehicle?.routed(routed.takeIf { track?.playState == AudioTrack.PLAYSTATE_PLAYING && it.isNotEmpty() })
        if (routed.isNotEmpty()) confirmed = routed
        val prospective = if (Build.VERSION.SDK_INT >= 33) {
            try {
                manager?.getAudioDevicesForAttributes(attributes).orEmpty()
            } catch (_: Exception) {
                emptyList()
            }
        } else emptyList()
        val selectedRoute = try {
            router?.getSelectedRoute(MediaRouter.ROUTE_TYPE_LIVE_AUDIO)
        } catch (_: Exception) {
            null
        }
        selectedRouteKey = if (router != null && selectedRoute != null) routeKey(router, selectedRoute) else null
        val remote = try {
            selectedRoute
                ?.takeIf { it != router?.defaultRoute }
                ?.let { route -> route.name?.toString()?.takeIf(String::isNotBlank)?.let { legacyPlaybackDevice(route.compatDeviceType, it) } }
        } catch (_: Exception) {
            null
        }
        val current = routed.ifEmpty { prospective.ifEmpty { if (remote == null) confirmed else emptyList() } }
        val routeSignature = current.map { "${it.id}:${it.type}" }.sorted().joinToString("|")
            .ifEmpty { remote?.let { "remote:${it.kind}:${it.name}" } ?: "default" }
        val spatializerState = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S_V2) {
            readSpatializerState(routeSignature)
        } else SpatializerState()
        PlaybackOutput.update(
            current,
            remote,
            spatializerAvailable = spatializerState.available,
            spatializerEnabled = spatializerState.enabled,
            immersiveAudioLevel = spatializerState.immersiveLevel,
            stereoSpatializationSupported = spatializerState.stereoSupported,
            multichannelSpatializationSupported = spatializerState.multichannelSupported,
            eightChannelSpatializationSupported = spatializerState.eightChannelSupported,
            formatProbe = spatializerState.formatProbe,
        )
    }

    fun close() {
        closed = true
        manager?.unregisterAudioDeviceCallback(devices)
        router?.removeCallback(legacy)
        track?.removeOnRoutingChangedListener(listener)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S_V2) unregisterSpatializerStateListener()
        track = null
        decks.clear()
        selectedRouteKey = null
        invalidateSpatializerCache()
        BluetoothLyrics.resetRoute()
        vehicle?.routed(null)
        PlaybackOutput.update(emptyList())
    }

    private fun routeKey(router: MediaRouter, info: MediaRouter.RouteInfo): String =
        "${info == router.defaultRoute}|${info.compatDeviceType}|${info.name}"

    private fun invalidateSpatializerCache() {
        cachedSpatializerKey = null
        cachedSpatializerState = null
    }

    private fun supportedOutputChannels(device: AudioDeviceInfo): Int =
        maxOf(device.channelCounts.maxOrNull() ?: 0, device.channelMasks.maxOfOrNull(Integer::bitCount) ?: 0,
            device.channelIndexMasks.maxOfOrNull(Integer::bitCount) ?: 0).takeIf { it > 0 } ?: 2

    @RequiresApi(Build.VERSION_CODES.S_V2)
    private fun readSpatializerState(routeSignature: String): SpatializerState {
        val spatializer = spatializerOrNull() ?: return SpatializerState()
        val available = try { spatializer.isAvailable } catch (_: Exception) { false }
        val enabled = try { spatializer.isEnabled } catch (_: Exception) { false }
        val immersiveLevel = try { spatializer.immersiveAudioLevel } catch (_: Exception) { 0 }
        val key = SpatializerProbeKey(routeSignature, available, enabled, immersiveLevel)
        if (key == cachedSpatializerKey) {
            cachedSpatializerState?.let { return it }
        }
        val active = available && enabled && immersiveLevel > 0
        val probe: ((AudioSpecification) -> Boolean)? = spatializer.takeIf { active }?.let { activeSpatializer ->
            { spec -> canSpatialize(activeSpatializer, spec) }
        }
        val stereoSupported = active && probe?.invoke(AudioSpecification(
            mime = "audio/raw", sampleRate = 48_000, bitsPerSample = 16, channels = 2,
        )) == true
        val multichannelSupported = active && probe?.invoke(AudioSpecification(
            mime = "audio/raw", sampleRate = 48_000, bitsPerSample = 16, channels = 6,
        )) == true
        val eightChannelSupported = active && probe?.invoke(AudioSpecification(
            mime = "audio/raw", sampleRate = 48_000, bitsPerSample = 16, channels = 8,
        )) == true
        return SpatializerState(available, enabled, immersiveLevel, stereoSupported, multichannelSupported,
            eightChannelSupported, probe).also {
            cachedSpatializerKey = key
            cachedSpatializerState = it
        }
    }

    @RequiresApi(Build.VERSION_CODES.S_V2)
    private fun spatializerOrNull(): Spatializer? = try { manager?.spatializer } catch (_: Exception) { null }

    @RequiresApi(Build.VERSION_CODES.S_V2)
    private fun registerSpatializerStateListener() {
        val spatializer = spatializerOrNull() ?: return
        val listener = object : Spatializer.OnSpatializerStateChangedListener {
            override fun onSpatializerAvailableChanged(spatializer: Spatializer, available: Boolean) {
                handler.post {
                    invalidateSpatializerCache()
                    refresh()
                }
            }
            override fun onSpatializerEnabledChanged(spatializer: Spatializer, enabled: Boolean) {
                handler.post {
                    invalidateSpatializerCache()
                    refresh()
                }
            }
        }
        spatializerStateListener = listener
        try {
            spatializer.addOnSpatializerStateChangedListener(contextMainExecutor(), listener)
        } catch (_: Exception) {
            spatializerStateListener = null
        }
    }

    @RequiresApi(Build.VERSION_CODES.S_V2)
    private fun unregisterSpatializerStateListener() {
        val spatializer = spatializerOrNull() ?: return
        val listener = spatializerStateListener as? Spatializer.OnSpatializerStateChangedListener ?: return
        try {
            spatializer.removeOnSpatializerStateChangedListener(listener)
        } catch (_: Exception) {
            // Route teardown must remain best-effort for platform API failures.
        }
        spatializerStateListener = null
    }

    @RequiresApi(Build.VERSION_CODES.S_V2)
    private fun contextMainExecutor() = handler.looper.thread.let { thread ->
        java.util.concurrent.Executor { command ->
            if (Thread.currentThread() === thread) command.run() else handler.post(command)
        }
    }

    @RequiresApi(Build.VERSION_CODES.S_V2)
    private fun canSpatialize(spatializer: Spatializer, specification: AudioSpecification): Boolean = try {
        val channels = specification.channels.takeIf { it in 1..8 } ?: return false
        val builder = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(specification.sampleRate.takeIf { it in 8_000..192_000 } ?: 48_000)
        when (channels) {
            1 -> builder.setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            2 -> builder.setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
            4 -> builder.setChannelMask(AudioFormat.CHANNEL_OUT_QUAD)
            6 -> builder.setChannelMask(AudioFormat.CHANNEL_OUT_5POINT1)
            8 -> builder.setChannelMask(AudioFormat.CHANNEL_OUT_7POINT1_SURROUND)
            else -> builder.setChannelIndexMask((1 shl channels) - 1)
        }
        spatializer.canBeSpatialized(attributes, builder.build())
    } catch (_: Exception) {
        false
    }
}

@OptIn(UnstableApi::class)
internal fun AudioSpecification.hasDecoder(): Boolean {
    if (mime == "audio/raw") return sampleRate > 0 && channels > 0
    val format = Format.Builder().setSampleMimeType(mime)
        .setSampleRate(sampleRate.takeIf { it > 0 } ?: Format.NO_VALUE)
        .setChannelCount(channels.takeIf { it > 0 } ?: Format.NO_VALUE)
        .setCodecs(codecs).build()
    return audioDecoderCapabilityOrFalse {
        MediaCodecUtil.getDecoderInfos(mime, false, false).any { it.isFormatSupported(CodaApplication.instance, format) }
    }
}

internal inline fun audioDecoderCapabilityOrFalse(probe: () -> Boolean): Boolean = try {
    probe()
} catch (_: Exception) {
    false
}
