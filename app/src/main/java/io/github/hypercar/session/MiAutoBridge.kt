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
    fun audioTaken(taken: Boolean) { active.get()?.audioTaken(taken) }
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

    fun snapshot(generation: Long): Bitmap? {
        val frame = active.get()?.takeIf { it.connected }?.frame()?.takeIf { it.generation == generation } ?: return null
        val bitmap = BitmapFactory.decodeByteArray(frame.jpeg, 0, frame.jpeg.size) ?: return null
        if (frameGeneration() == generation) return bitmap
        bitmap.recycle()
        return null
    }

    internal data class Frame(val jpeg: ByteArray, val generation: Long, val sampledAt: Long)

    class Session(
        private val context: Context, val packageName: String, private val engine: Long, private val current: () -> Boolean,
        private val openHc: Boolean,
    ) : ServiceConnection {
        private val uid = context.packageManager.getApplicationInfo(packageName, 0).uid
        private val reply = Messenger(Handler(Looper.getMainLooper(), ::receive))
        private val ready = CompletableDeferred<Unit>()
        @Volatile private var remote: Messenger? = null
        @Volatile private var attached = false
        @Volatile private var bound = false
        @Volatile private var closed = false
        @Volatile private var night: Boolean? = null
        @Volatile private var audioTaken: Boolean? = null
        @Volatile var call: Iap2CallReport? = null
            private set
        @Volatile private var linked = false
        private var lastGpsTimestamp = Long.MIN_VALUE
        private var lastGpsSentAt = -500L
        @Volatile private var recording = false
        @Volatile private var micStarted = false
        @Volatile private var cue: NavigationCue? = null
        @Volatile private var cueAt = 0L
        @Volatile private var image: Frame? = null
        @Volatile private var mirrorGeneration: Long? = null
        @Volatile var music: Iap2NowPlaying? = null
            private set
        val connected: Boolean get() = !closed && active.get() === this && attached && current()
        val linkedToPhone: Boolean get() = connected && linked
        fun linkedCall() = call.takeIf { linkedToPhone }

        suspend fun open() {
            val intent = Intent().setComponent(ComponentName(packageName, if (openHc) OpenHcSource.BRIDGE_SERVICE else Wire.SERVICE))
            bound = runCatching { context.bindService(intent, this, Context.BIND_AUTO_CREATE) }.getOrDefault(false)
            if (bound) withTimeoutOrNull(1200) { ready.await() }
        }

        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            if (closed || active.get() !== this || !current()) return
            remote = Messenger(binder)
            sendRaw(Wire.ATTACH, Wire.VERSION, Wire.CAP_RETURN_TO_CAR)
        }

        override fun onServiceDisconnected(name: ComponentName) { reset() }
        override fun onBindingDied(name: ComponentName) { close() }
        override fun onNullBinding(name: ComponentName) { close() }

        private fun reset() {
            attached = false
            remote = null
            music = null
            call = null
            updateCarLink(false)
            recording = false
            micStarted = false
            HudSourceWrites.publish { cue = null; image = null }
        }

        fun close() {
            if (closed) return
            closed = true
            active.compareAndSet(this, null)
            sendRaw(Wire.DETACH)
            if (bound) runCatching { context.unbindService(this) }
            reset()
            ready.complete(Unit)
        }

        private fun receive(msg: Message): Boolean {
            if (msg.sendingUid != uid || closed || active.get() !== this || !current() || remote == null) return true
            if (msg.what == Wire.READY && msg.arg1 == Wire.VERSION) {
                attached = true
                night?.let { send(Wire.NIGHT, if (it) 1 else 0) }
                audioTaken?.let { send(Wire.AUDIO_TAKE, if (it) 1 else 0) }
                ready.complete(Unit)
                return true
            }
            if (!connected) return true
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
                }
                Wire.RECORDING -> recording = linked && msg.arg1 != 0
                Wire.LINK -> updateCarLink(msg.arg1 != 0)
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

        @Synchronized fun startVoice(retry: Boolean = false): Boolean {
            if (retry || !micStarted) micStarted = key(0xcf)
            return micStarted
        }

        @Synchronized fun microphone(data: ByteArray, rate: Int, end: Boolean) {
            if (!connected) return
            if (end) {
                if (micStarted) send(Wire.KEY, 0x100cf)
                micStarted = false
                sendRaw(Wire.MICROPHONE, rate, 1)
                return
            }
            if (data.size !in 2..Wire.MAX_PCM || data.size % 2 != 0 || rate !in 8000..48000) return
            if (!openHc && !startVoice()) return
            if (recording) sendRaw(Wire.MICROPHONE, rate, data = Bundle().apply {
                putByteArray("pcm", data)
                putLong("sentAtMs", SystemClock.elapsedRealtime())
            })
        }

        @Synchronized private fun updateCarLink(connected: Boolean) {
            linked = connected
            if (!connected) {
                mirrorGeneration = null
                recording = false
                micStarted = false
                lastGpsTimestamp = Long.MIN_VALUE
                lastGpsSentAt = -500L
            }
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

        fun key(usage: Int) = linked && send(Wire.KEY, usage)

        private fun send(what: Int, arg: Int) = connected && sendRaw(what, arg)
        private fun sendRaw(what: Int, arg: Int = 0, arg2: Int = 0, data: Bundle = Bundle()): Boolean {
            val service = remote ?: return false
            val message = Message.obtain(null, what, arg, arg2).apply { replyTo = reply; this.data = data }
            return runCatching { service.send(message); true }.getOrDefault(false)
        }

        private fun readMusic(data: Bundle): Iap2NowPlaying {
            val playing = data.getBoolean("playing")
            val elapsed = data.getLong("elapsed").coerceAtLeast(0L)
            return Iap2NowPlaying(data.getString("title").orEmpty(), data.getString("artist").orEmpty(),
                data.getString("album").orEmpty(), appName = if (openHc) "OpenHC" else "MiAuto",
                durationMs = data.getLong("duration").coerceAtLeast(0L), elapsedMs = elapsed,
                status = if (playing) 1 else 2, appBundleId = packageName,
                artwork = data.getByteArray("artwork")?.takeIf { it.size in 1..Wire.MAX_ARTWORK },
                positionAnchor = if (openHc) null else
                    MediaPlaybackPositionAnchor(elapsed, System.nanoTime() / 1_000_000L, if (playing) 1f else 0f))
        }
    }

    internal fun navigationCue(data: Bundle, generation: Long): NavigationCue {
        val instruction = data.getString("instruction").orEmpty().replace('\u0000', ' ').take(128)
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
        val parsed = AmapNotificationParser.parse(listOf("前方${meters ?: 0}米后$instruction"), ongoing = true)
        return NavigationCue(instruction, parsed?.maneuver, meters,
            nextRoad = road, sourceName = "MiAuto", routeGeneration = generation)
    }
}
