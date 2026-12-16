package io.github.hypercar.session

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.SystemClock
import io.github.hypercar.bridge.CarLinkBridge as Wire
import io.github.hypercar.carui.MediaPlaybackPositionAnchor
import io.github.hypercar.carui.MediaPlaybackDetails
import io.github.hypercar.carui.CarAudioCapture
import io.github.hypercar.core.RustCoreBridge
import io.github.hypercar.iap2.Iap2CallReport
import io.github.hypercar.iap2.Iap2CallSample
import io.github.hypercar.iap2.Iap2CallState
import io.github.hypercar.iap2.Iap2NowPlaying
import io.github.hypercar.iap2.MiAutoVehicleGps
import io.github.hypercar.navigation.AmapNotificationParser
import io.github.hypercar.navigation.HudSourceWrites
import io.github.hypercar.navigation.NavigationCue
import io.github.hypercar.navigation.NavigationRouteGenerations
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToLong

/** The Binder connection is owned by the CarPlay video session, including on engine replacement. */
internal object MiAutoBridge {
    private val active = AtomicReference<Session?>()
    fun sleepingTouchTarget(packageName: String?): Session? =
        active.get()?.takeIf { it.packageName == packageName && it.canBridgeTouch() }
    @Volatile private var openHcCallArm: Pair<Long, Long>? = null

    fun armOpenHcCall(engine: Long, token: Long) { openHcCallArm = engine to token }
    fun isOpenHcCallToken(token: Long): Boolean = openHcCallArm?.second == token

    suspend fun open(context: Context, packageName: String, engine: Long, current: () -> Boolean,
                     openHc: Boolean = false): Session {
        val session = Session(context.applicationContext, packageName, engine, current, openHc)
        active.getAndSet(session)?.close()
        try {
            session.open()
            return session
        } catch (error: Throwable) {
            session.close()
            throw error
        }
    }

    fun key(usage: Int): Boolean = active.get()?.key(usage) == true
    fun vehicleGps(fix: MiAutoVehicleGps) { active.get()?.vehicleGps(fix) }
    fun night(night: Boolean) { active.get()?.night(night) }
    fun audioTaken(engine: Long, taken: Boolean) {
        active.get()?.takeIf { it.engine == engine }?.audioTaken(taken)
    }
    fun assistantRoutingChanged(packageName: String, enabled: Boolean) {
        active.get()?.takeIf { it.packageName == packageName }?.assistantRouting(enabled)
    }
    fun capturedAssistantPcm(packageName: String, pcm: ShortArray) {
        val session = active.get()?.takeIf { it.packageName == packageName && it.linkedToPhone } ?: return
        val bytes = ByteArray(pcm.size * 2)
        for (index in pcm.indices) {
            val value = pcm[index].toInt()
            bytes[index * 2] = value.toByte()
            bytes[index * 2 + 1] = (value shr 8).toByte()
        }
        session.receiveAssistantAudio(bytes, 48_000, 2)
    }
    fun capturedAssistantEnded(packageName: String) {
        active.get()?.takeIf { it.packageName == packageName }?.stopAssistantAudio()
    }
    fun callSample(): Iap2CallSample {
        val session = active.get()
        val startedAt = System.nanoTime() / 1_000_000L
        val call = session?.linkedCall()
        return Iap2CallSample.Known(call?.state ?: Iap2CallState.DISCONNECTED,
            startedAt = startedAt, calls = listOfNotNull(call)) {
            HyperCarRepo.receiverBridgeActive && active.get() === session && session?.linkedCall() === call
        }
    }
    fun nowPlaying(): Iap2NowPlaying? = active.get()?.takeIf { it.linkedToPhone }?.music
    fun navigation(): NavigationCue? = active.get()?.takeIf { it.connected }?.navigation()
    fun frameGeneration(): Long? = active.get()?.takeIf { it.connected }?.frame()?.generation
    fun startVoice() {
        val sent = active.get()?.startVoice(retry = true) == true
        HyperCarRepo.log("MIAUTO-VOICE: ICCOA wake queued=$sent")
    }
    fun microphone(data: ByteArray, rate: Int, end: Boolean) { active.get()?.microphone(data, rate, end) }
    fun acquireFrame(generation: Long): Long = HudSourceWrites.tryAcquireIfCurrent { frameGeneration() == generation }
    fun releaseFrame(stamp: Long) = HudSourceWrites.release(stamp)

    fun frameSize(generation: Long): Pair<Int, Int>? {
        val frame = active.get()?.frame()?.takeIf { it.generation == generation } ?: return null
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(frame.jpeg, 0, frame.jpeg.size, options)
        return options.outWidth to options.outHeight
    }

    fun snapshot(generation: Long): Bitmap? {
        val frame = active.get()?.takeIf { it.connected }?.frame()?.takeIf { it.generation == generation } ?: return null
        val bitmap = BitmapFactory.decodeByteArray(frame.jpeg, 0, frame.jpeg.size) ?: return null
        if (frameGeneration() == generation) return bitmap
        bitmap.recycle()
        return null
    }

    internal data class Frame(val jpeg: ByteArray, val generation: Long, val sampledAt: Long)

    class Session(
        private val context: Context, val packageName: String, internal val engine: Long, private val current: () -> Boolean,
        private val openHc: Boolean,
    ) : ServiceConnection {
        private val uid = context.packageManager.getApplicationInfo(packageName, 0).uid
        private class Endpoint(val generation: Any, val service: Messenger, val reply: Messenger)
        private val main = Handler(Looper.getMainLooper())
        private val ready = CompletableDeferred<Unit>()
        private val retryBinding = Runnable { bind() }
        private val attachDeadline = Runnable { recoverUnattachedBinding() }
        @Volatile private var remote: Endpoint? = null
        @Volatile private var attached = false
        @Volatile private var bound = false
        @Volatile private var closed = false
        @Volatile private var night: Boolean? = null
        @Volatile private var audioTaken: Boolean? = null
        @Volatile var call: Iap2CallReport? = null
            private set
        @Volatile private var linked = false
        @Volatile private var miAutoPhoneFlags: Int? = null
        @Volatile private var miAutoReportedCall: Iap2CallReport? = null
        private var miAutoFocus = emptyMap<Int, Int>()
        @Volatile private var openHcKeysReady: Boolean? = null
        private var openHcAssistantActive = false
        @Volatile private var touchReady = false

        fun canBridgeTouch() = openHc && touchReady && connected &&
            context.getSystemService(android.os.PowerManager::class.java)?.isInteractive == false

        fun forwardTouch(display: Int, event: android.view.MotionEvent) {
            if (touchReady && connected)
                sendRaw(Wire.OPENHC_TOUCH, display, data = Bundle().apply { putParcelable("motion", event) })
        }
        private val audioToken = RustCoreBridge.nativeVoiceKeyToken()
        private var assistantFormat: Pair<Int, Int>? = null
        private val assistantStop = Runnable { stopAssistantAudio() }
        private var callEndpoint: OpenHcCallAudio? = null
        private var callAudioActive = false
        private var retryCallAt = 0L
        private var callOffers = 0
        private var lastGpsTimestamp = Long.MIN_VALUE
        private var lastGpsSentAt = -500L
        @Volatile private var recording = false
        private var assistantMicRequested = false
        @Volatile private var micStarted = false
        @Volatile private var cue: NavigationCue? = null
        @Volatile private var cueAt = 0L
        @Volatile private var image: Frame? = null
        @Volatile private var mirrorGeneration: Long? = null
        @Volatile var music: Iap2NowPlaying? = null
            private set
        val connected: Boolean get() = !closed && active.get() === this && attached && current()
        val linkedToPhone: Boolean get() = connected && linked
        fun linkedCall() = (call ?: miAutoReportedCall).takeIf { linkedToPhone }

        suspend fun open() {
            bind()
            if (bound) withTimeoutOrNull(1200) { ready.await() }
        }

        @Synchronized private fun bind() {
            if (bound || closed || active.get() !== this || !current()) return
            val intent = Intent().setComponent(ComponentName(packageName, if (openHc) OpenHcSource.BRIDGE_SERVICE else Wire.SERVICE))
            bound = runCatching { context.bindService(intent, this, Context.BIND_AUTO_CREATE) }.getOrDefault(false)
            if (bound) main.postDelayed(attachDeadline, 8_000L) else scheduleRebind()
        }

        @Synchronized private fun recoverUnattachedBinding() {
            if (closed || attached || !bound || active.get() !== this || !current()) return
            HyperCarRepo.log("CARUI: projection bridge handshake timed out package=$packageName")
            unbind()
            reset()
            scheduleRebind()
        }

        private fun scheduleRebind() {
            main.removeCallbacks(retryBinding)
            if (!closed && current()) main.postDelayed(retryBinding, 3_000L)
        }

        @Synchronized override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            if (closed || active.get() !== this || !current()) return
            reset()
            val generation = Any()
            val handler = Handler(main.looper) { receive(generation, it) }
            remote = Endpoint(generation, Messenger(binder), Messenger(handler))
            var flags = Wire.CAP_RETURN_TO_CAR
            if (openHc) {
                flags = flags or Wire.CAP_OPENHC_STATUS
                if (audioToken != 0L && HyperCarRepo.supportsReceiverAudio()) {
                    flags = flags or Wire.CAP_OPENHC_ASSISTANT_AUDIO or Wire.CAP_OPENHC_CALL_AUDIO
                }
            } else {
                flags = flags or Wire.CAP_MIAUTO_STATE
            }
            sendRaw(Wire.ATTACH, Wire.VERSION, flags)
        }

        @Synchronized override fun onServiceDisconnected(name: ComponentName) {
            reset()
            if (bound && !closed && current()) {
                main.removeCallbacks(attachDeadline)
                main.postDelayed(attachDeadline, 8_000L)
            }
        }
        @Synchronized override fun onBindingDied(name: ComponentName) {
            if (closed) return
            unbind()
            reset()
            scheduleRebind()
        }
        override fun onNullBinding(name: ComponentName) { close() }

        private fun reset() {
            attached = false
            remote = null
            updateCarLink(false)
            openHcKeysReady = null
            recording = false
            micStarted = false
        }

        @Synchronized fun close() {
            if (closed) return
            closed = true
            active.compareAndSet(this, null)
            sendRaw(Wire.DETACH)
            main.removeCallbacks(retryBinding)
            unbind()
            reset()
            ready.complete(Unit)
        }

        private fun unbind() {
            main.removeCallbacks(attachDeadline)
            if (!bound) return
            bound = false
            runCatching { context.unbindService(this) }
        }

        private fun receive(generation: Any, msg: Message): Boolean {
            if (msg.sendingUid != uid || closed || active.get() !== this || !current() ||
                remote?.generation !== generation) return true
            if (msg.what == Wire.READY && msg.arg1 == Wire.VERSION) {
                touchReady = openHc && msg.data.getBoolean(Wire.OPENHC_TOUCH_READY)
                attached = true
                main.removeCallbacks(attachDeadline)
                night?.let { send(Wire.NIGHT, if (it) 1 else 0) }
                HyperCarRepo.withReceiverAudioState(engine, ::audioTaken)
                if (!openHc) assistantRouting(CarAudioCapture.capturesAssistant(packageName))
                ready.complete(Unit)
                return true
            }
            if (!connected) return true
            if (msg.what != Wire.LINK && !linkedToPhone) return true
            when (msg.what) {
                Wire.NAVIGATION -> HudSourceWrites.publish {
                    if (!connected) return@publish
                    cueAt = SystemClock.elapsedRealtime()
                    cue = if (msg.arg1 == 0) null else navigationCue(msg.data,
                        cue?.routeGeneration ?: NavigationRouteGenerations.next())
                    if (cue == null) image = null
                }
                Wire.MUSIC -> {
                    val wasPlaying = music?.status == 1
                    music = if (msg.arg1 == 0) null else readMusic(msg.data)
                    val playing = music?.status == 1
                    if (wasPlaying != playing) {
                        if (playing) HyperCarRepo.requestPlaybackAudio(engine)
                        HyperCarRepo.notifyMediaPlayback(engine, playing)
                    }
                }
                Wire.CALL -> {
                    val state = Iap2CallState.entries.firstOrNull { it.wireValue == msg.arg1 }
                    call = state?.takeUnless { it == Iap2CallState.DISCONNECTED }?.let {
                        Iap2CallReport(it, id = if (openHc) OpenHcSource.ID else MiAutoSource.ID,
                            number = msg.data.getString("number")?.takeIf(String::isNotBlank),
                            name = msg.data.getString("name")?.takeIf(String::isNotBlank))
                    }
                    syncAssistantMic()
                    if (openHc && state != Iap2CallState.ACTIVE) {
                        stopCallAudio()
                        retryCallAt = 0L
                        callOffers = 0
                    }
                }
                Wire.RECORDING -> {
                    recording = linked && msg.arg1 != 0
                    syncAssistantMic()
                }
                Wire.LINK -> updateCarLink(msg.arg1 != 0)
                Wire.MIAUTO_PHONE_STATE -> if (!openHc && linkedToPhone) {
                    val previous = miAutoPhoneFlags
                    miAutoPhoneFlags = msg.arg1
                    val callCode = msg.data.getInt("modemCall")
                    val fallback = Iap2CallState.entries.firstOrNull { it.wireValue == callCode }
                        ?.takeUnless { it == Iap2CallState.DISCONNECTED }
                        ?: Iap2CallState.ACTIVE.takeIf { msg.arg1 and Wire.MIAUTO_VOIP_CALL != 0 }
                    miAutoReportedCall = miAutoReportedCall?.takeIf { it.state == fallback }
                        ?: fallback?.let { Iap2CallReport(it, id = MiAutoSource.ID) }
                    syncAssistantMic()
                    if (previous != msg.arg1) {
                        val assistant = msg.arg1 and Wire.MIAUTO_ASSISTANT_ACTIVE != 0
                        if (assistant && audioTaken != true &&
                            previous?.and(Wire.MIAUTO_ASSISTANT_ACTIVE) != Wire.MIAUTO_ASSISTANT_ACTIVE) {
                            HyperCarRepo.requestPlaybackAudio(engine)
                        }
                        HyperCarRepo.log("MIAUTO-STATE: assistant=$assistant phoneMic=${msg.arg1 and Wire.MIAUTO_PHONE_MIC_IN_USE != 0}" +
                            " recorder=${msg.arg1 and (Wire.MIAUTO_RECORDING_ASSISTANT or Wire.MIAUTO_RECORDING_CALL)}")
                    }
                }
                Wire.MIAUTO_AUDIO_FOCUS -> if (!openHc && linkedToPhone) {
                    val focus = (Wire.MIAUTO_AUDIO_MEDIA..Wire.MIAUTO_AUDIO_RING).mapNotNull { lane ->
                        val key = lane.toString()
                        if (msg.data.containsKey(key)) lane to msg.data.getInt(key) else null
                    }.toMap()
                    if (focus != miAutoFocus) {
                        val assistantLane = Wire.MIAUTO_AUDIO_ASSISTANT
                        if (focus[assistantLane] == android.media.AudioManager.AUDIOFOCUS_GAIN &&
                            miAutoFocus[assistantLane] != android.media.AudioManager.AUDIOFOCUS_GAIN &&
                            audioTaken != true && miAutoPhoneFlags?.and(Wire.MIAUTO_ASSISTANT_ACTIVE) != Wire.MIAUTO_ASSISTANT_ACTIVE) {
                            HyperCarRepo.requestPlaybackAudio(engine)
                        }
                        miAutoFocus = focus
                        HyperCarRepo.log("MIAUTO-AUDIO: phone focus by lane=$focus")
                    }
                }
                Wire.OPENHC_STATUS -> if (openHc) {
                    openHcKeysReady = msg.arg1 and Wire.OPENHC_KEYS_READY != 0
                    val assistant = linkedToPhone && msg.arg1 and Wire.OPENHC_ASSISTANT_ACTIVE != 0
                    if (openHcAssistantActive != assistant) {
                        openHcAssistantActive = assistant
                        syncAssistantMic()
                        if (assistant) HyperCarRepo.requestPlaybackAudio(engine)
                        HyperCarRepo.log("OPENHC-VOICE: assistant active=$assistant")
                    }
                }
                Wire.OPENHC_ASSISTANT_PCM, Wire.OPENHC_CALL_PCM -> if (openHc && linkedToPhone) {
                    val pcm = msg.data.getByteArray("pcm")
                    val sentAt = msg.data.getLong("sentAtMs", Long.MIN_VALUE)
                    val rate = msg.arg1
                    val channels = msg.arg2
                    val now = SystemClock.elapsedRealtime()
                    if (audioToken != 0L && rate in 8_000..48_000 && channels in 1..2 && pcm != null &&
                        pcm.size in 2..Wire.MAX_PCM && pcm.size % (channels * 2) == 0 && sentAt in (now - 500)..now) {
                        if (msg.what == Wire.OPENHC_ASSISTANT_PCM) receiveAssistantAudio(pcm, rate, channels)
                        else receiveCallAudio(pcm, rate, channels, now)
                    }
                }
                Wire.RETURN_TO_CAR -> if (linkedToPhone) {
                    val queued = RustCoreBridge.nativeRequestHostUi()
                    HyperCarRepo.log("CARUI: 返回车机 package=$packageName queued=$queued")
                }
                Wire.CLUSTER_FRAME -> HudSourceWrites.publish {
                    if (!linkedToPhone) return@publish
                    val generation = if (openHc) {
                        mirrorGeneration ?: NavigationRouteGenerations.next().also { mirrorGeneration = it }
                    } else navigation()?.routeGeneration ?: return@publish
                    val jpeg = msg.data.getByteArray("jpeg")?.takeIf { it.size in 1..Wire.MAX_ARTWORK } ?: return@publish
                    image = Frame(jpeg, generation, SystemClock.elapsedRealtime())
                }
            }
            return true
        }

        fun navigation() = cue?.takeIf { linkedToPhone && SystemClock.elapsedRealtime() - cueAt in 0..90_000L }
        fun frame() = image?.takeIf { linkedToPhone &&
            it.generation == (if (openHc) mirrorGeneration else navigation()?.routeGeneration) &&
            SystemClock.elapsedRealtime() - it.sampledAt in 0..4_000L }

        fun night(value: Boolean) {
            night = value
            send(Wire.NIGHT, if (value) 1 else 0)
        }

        fun audioTaken(value: Boolean) {
            audioTaken = value
            send(Wire.AUDIO_TAKE, if (value) 1 else 0)
        }

        fun assistantRouting(enabled: Boolean) {
            if (!openHc) send(Wire.MIAUTO_ASSISTANT_ROUTE, if (enabled) 1 else 0)
        }

        @Synchronized fun startVoice(retry: Boolean = false): Boolean {
            if (retry || !micStarted) micStarted = key(0xcf)
            return micStarted
        }

        @Synchronized fun microphone(data: ByteArray, rate: Int, end: Boolean) {
            if (!connected) return
            if (end) {
                if (micStarted && miAutoPhoneFlags?.and(Wire.MIAUTO_RECORDING_CALL) != Wire.MIAUTO_RECORDING_CALL) {
                    send(Wire.KEY, 0x100cf)
                }
                micStarted = false
                sendRaw(Wire.MICROPHONE, rate, 1)
                return
            }
            if (data.size !in 2..Wire.MAX_PCM || data.size % 2 != 0 || rate !in 8000..48000) return
            if (!openHc && miAutoPhoneFlags == null && !startVoice()) return
            if (recording && !callAudioActive) sendMicrophone(data, rate)
        }

        private fun sendMicrophone(data: ByteArray, rate: Int) {
            sendRaw(Wire.MICROPHONE, rate, data = Bundle().apply {
                putByteArray("pcm", data)
                putLong("sentAtMs", SystemClock.elapsedRealtime())
            })
        }

        // The recorder and its purpose arrive independently. Request a state, never
        // toggle: a steering-wheel key may already have opened the same capture.
        @Synchronized private fun syncAssistantMic() {
            val flags = miAutoPhoneFlags ?: 0
            // Some ICCOA versions report voice=false even during assistant dictation.
            val assistantRecorder = if (openHc) openHcAssistantActive && !callAudioActive
                else flags and Wire.MIAUTO_RECORDING_ASSISTANT != 0 ||
                (flags and Wire.MIAUTO_RECORDING_CALL != 0 &&
                    flags and Wire.MIAUTO_ASSISTANT_ACTIVE != 0)
            val wanted = linkedToPhone && recording && assistantRecorder &&
                linkedCall() == null && flags and Wire.MIAUTO_VOIP_CALL == 0
            if (wanted == assistantMicRequested) return
            val queued = RustCoreBridge.nativeMiAutoAssistantMic(audioToken, wanted)
            if (queued || !wanted) assistantMicRequested = wanted
            val source = if (openHc) "OPENHC" else "MIAUTO"
            HyperCarRepo.log("$source-MIC: car capture requested=$wanted queued=$queued")
        }

        @Synchronized private fun updateCarLink(connected: Boolean) {
            linked = connected
            if (!connected) {
                syncAssistantMic()
                val wasPlaying = music?.status == 1
                music = null
                call = null
                if (wasPlaying && !closed && active.get() === this && current()) {
                    HyperCarRepo.notifyMediaPlayback(engine, false)
                }
                HudSourceWrites.publish { cue = null; image = null }
                miAutoPhoneFlags = null
                miAutoReportedCall = null
                miAutoFocus = emptyMap()
                openHcAssistantActive = false
                stopAssistantAudio()
                stopCallAudio()
                retryCallAt = 0L
                callOffers = 0
                mirrorGeneration = null
                recording = false
                micStarted = false
                lastGpsTimestamp = Long.MIN_VALUE
                lastGpsSentAt = -500L
            }
        }

        @Synchronized internal fun receiveAssistantAudio(pcm: ByteArray, rate: Int, channels: Int) {
            if (!linkedToPhone || audioToken == 0L) return
            val format = rate to channels
            RustCoreBridge.nativePushBridgeAssistantAudio(audioToken, pcm, rate, channels, assistantFormat != format)
            assistantFormat = format
            main.removeCallbacks(assistantStop)
            main.postDelayed(assistantStop, 350L)
        }

        @Synchronized internal fun stopAssistantAudio() {
            main.removeCallbacks(assistantStop)
            if (assistantFormat == null) return
            assistantFormat = null
            RustCoreBridge.nativeStopBridgeAssistantAudio(audioToken)
        }

        @Synchronized private fun receiveCallAudio(pcm: ByteArray, rate: Int, channels: Int, now: Long) {
            if (!linkedToPhone || call?.state != Iap2CallState.ACTIVE) return
            if (callEndpoint == null && callOffers < 2 && now >= retryCallAt) {
                val arm = openHcCallArm?.takeIf { it.first == engine } ?: return
                retryCallAt = now + 3_000L
                HyperCarRepo.requestPlaybackAudio(engine)
                callEndpoint = OpenHcCallAudio.offer(arm.second, ::callAudioReady, ::callAudioMic, ::callAudioClosed)
                    ?.also { endpoint ->
                        callOffers++
                        main.postDelayed({ retirePendingCall(endpoint) }, 12_000L)
                    }
                callEndpoint?.start()
            }
            callEndpoint?.accept(pcm, rate, channels)
        }

        @Synchronized private fun retirePendingCall(endpoint: OpenHcCallAudio) {
            if (endpoint === callEndpoint && !callAudioActive) stopCallAudio()
        }

        @Synchronized private fun callAudioReady(endpoint: OpenHcCallAudio) {
            if (endpoint !== callEndpoint || !linkedToPhone) return
            callAudioActive = send(Wire.OPENHC_CALL_AUDIO_ACTIVE, 1)
            if (callAudioActive) HyperCarRepo.log("OPENHC-CALL: dedicated audio active")
            else stopCallAudio()
        }

        @Synchronized private fun callAudioMic(endpoint: OpenHcCallAudio, pcm: ByteArray) {
            if (endpoint !== callEndpoint || !callAudioActive || !linkedToPhone ||
                call?.state != Iap2CallState.ACTIVE || !recording) return
            for (offset in pcm.indices step Wire.MAX_PCM) {
                val part = pcm.copyOfRange(offset, (offset + Wire.MAX_PCM).coerceAtMost(pcm.size))
                sendMicrophone(part, OpenHcCallAudio.RATE)
            }
        }

        @Synchronized private fun callAudioClosed(endpoint: OpenHcCallAudio) {
            if (endpoint === callEndpoint) stopCallAudio()
        }

        @Synchronized private fun stopCallAudio() {
            val endpoint = callEndpoint
            callEndpoint = null
            if (callAudioActive) send(Wire.OPENHC_CALL_AUDIO_ACTIVE, 0)
            callAudioActive = false
            endpoint?.close()
        }

        @Synchronized fun vehicleGps(fix: MiAutoVehicleGps) {
            if (!connected || !linked || fix.timestampMs <= lastGpsTimestamp) return
            val now = SystemClock.elapsedRealtime()
            if (now - lastGpsSentAt < 500) return
            if (sendRaw(Wire.VEHICLE_GPS, data = Bundle().apply {
                    putDouble("latitude", fix.latitude)
                    putDouble("longitude", fix.longitude)
                    putDouble("altitudeMeters", fix.altitudeMeters)
                    putDouble("speedMetersPerSecond", fix.speedMetersPerSecond)
                    putDouble("headingDegrees", fix.headingDegrees)
                    putInt("satellitesUsed", fix.satellitesUsed)
                    putLong("timestampMs", fix.timestampMs)
                    putLong("sentAtMs", now)
                })) {
                lastGpsTimestamp = fix.timestampMs
                lastGpsSentAt = now
            }
        }

        fun key(usage: Int) = linked && openHcKeysReady != false && send(Wire.KEY, usage)

        private fun send(what: Int, arg: Int) = connected && sendRaw(what, arg)
        private fun sendRaw(what: Int, arg: Int = 0, arg2: Int = 0, data: Bundle = Bundle()): Boolean {
            val endpoint = remote ?: return false
            val message = Message.obtain(null, what, arg, arg2).apply { replyTo = endpoint.reply; this.data = data }
            return runCatching { endpoint.service.send(message); true }.getOrDefault(false)
        }

        private fun readMusic(data: Bundle): Iap2NowPlaying {
            val playing = data.getBoolean("playing")
            val elapsed = data.getLong("elapsed").coerceAtLeast(0L)
            return Iap2NowPlaying(data.getString("title").orEmpty(), data.getString("artist").orEmpty(),
                data.getString("album").orEmpty(), appName = if (openHc) "OpenHC" else "MiAuto",
                durationMs = data.getLong("duration").coerceAtLeast(0L), elapsedMs = elapsed,
                status = if (playing) 1 else 2, appBundleId = packageName,
                artwork = data.getByteArray("artwork")?.takeIf { it.size in 1..Wire.MAX_ARTWORK },
                details = MediaPlaybackDetails(
                    composer = data.getString("composer").orEmpty().take(192),
                    liked = data.getBoolean("favorite").takeIf { data.containsKey("favorite") },
                ),
                positionAnchor = if (openHc) null else
                    MediaPlaybackPositionAnchor(elapsed, System.nanoTime() / 1_000_000L, if (playing) 1f else 0f))
        }
    }

    internal fun navigationCue(data: Bundle, generation: Long): NavigationCue {
        val primary = data.getString("instruction").orEmpty().replace('\u0000', ' ').trim()
        val detail = data.getString("detail").orEmpty().replace('\u0000', ' ').trim()
        val instruction = listOf(primary, detail).filter(String::isNotBlank).distinct().joinToString(" · ").take(128)
        val road = data.getString("road").orEmpty().replace('\u0000', ' ').take(128)
        val distance = data.getString("distance")?.trim()?.toDoubleOrNull()
        val scale = when (data.getString("unit")?.trim()?.lowercase()) {
            "m", "米" -> 1.0
            "km", "公里", "千米" -> 1000.0
            "mi", "英里" -> 1609.344
            else -> null
        }
        val meters = if (distance != null && scale != null) (distance * scale)
            .takeIf { it.isFinite() && it in 0.0..1_000_000.0 }?.roundToLong() else null
        val parsed = AmapNotificationParser.parse(listOf("前方${meters ?: 0}米后${primary.ifBlank { detail }}"), ongoing = true)
        return NavigationCue(instruction, parsed?.maneuver, meters,
            nextRoad = road, sourceName = "MiAuto", routeGeneration = generation)
    }
}
