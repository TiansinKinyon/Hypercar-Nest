package io.github.hypercar.session

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import io.github.hypercar.core.RustCoreBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Connects HiCar call PCM to the same native telephony transport used by the system call bridge. */
internal class OpenHcCallAudio private constructor(
    private val socket: ParcelFileDescriptor,
    private val onReady: (OpenHcCallAudio) -> Unit,
    private val onMic: (OpenHcCallAudio, ByteArray) -> Unit,
    private val onClosed: (OpenHcCallAudio) -> Unit,
) : Closeable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val closed = AtomicBoolean()
    private val downlink = Channel<ByteArray>(8, BufferOverflow.DROP_OLDEST)
    private var resamplePhase = 0
    private var inputRate = 0

    fun start() {
        scope.launch {
            try {
                val input = DataInputStream(FileInputStream(socket.fileDescriptor))
                val output = DataOutputStream(FileOutputStream(socket.fileDescriptor))
                if (input.readUnsignedByte() != 1) return@launch
                val first = downlink.receive()
                val firstLength = first.size.coerceAtMost(1920)
                output.writeShort(firstLength)
                output.write(first, 0, firstLength)
                output.writeByte(1)
                onReady(this@OpenHcCallAudio)
                launch {
                    try {
                        if (firstLength < first.size) output.write(first, firstLength, first.size - firstLength)
                        for (packet in downlink) output.write(packet)
                    } catch (error: java.io.IOException) {
                        if (!closed.get()) HyperCarRepo.log("OPENHC-CALL: PCM write ended: ${error.message}")
                    } finally { close() }
                }
                while (!closed.get()) {
                    val length = input.readUnsignedShort()
                    if (length == 0x8000) {
                        input.readLong() // Native speaker receipt, not microphone data.
                        continue
                    }
                    if (length !in 2..0x7ffe || length % 2 != 0) break
                    val pcm = ByteArray(length)
                    input.readFully(pcm)
                    onMic(this@OpenHcCallAudio, pcm)
                }
            } catch (error: java.io.IOException) {
                if (!closed.get()) HyperCarRepo.log("OPENHC-CALL: PCM socket ended: ${error.message}")
            } finally { close() }
        }
    }

    // Called by the session's single Binder receiver. The native socket expects mono PCM, no framing after the first write.
    fun accept(pcm: ByteArray, rate: Int, channels: Int) {
        if (closed.get()) return
        if (inputRate != rate) {
            inputRate = rate
            resamplePhase = 0
        }
        if (rate == RATE && channels == 1) {
            downlink.trySend(pcm)
            return
        }
        val output = ByteArray((pcm.size / (channels * 2) * RATE / rate + 1) * 2)
        var written = 0
        fun sample(offset: Int) = ((pcm[offset].toInt() and 255) or (pcm[offset + 1].toInt() shl 8))
        for (offset in pcm.indices step channels * 2) {
            val mono = if (channels == 2) (sample(offset) + sample(offset + 2)) / 2 else sample(offset)
            resamplePhase += RATE
            while (resamplePhase >= rate) {
                output[written++] = mono.toByte()
                output[written++] = (mono shr 8).toByte()
                resamplePhase -= rate
            }
        }
        if (written > 0) downlink.trySend(output.copyOf(written))
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        downlink.cancel()
        runCatching { Os.shutdown(socket.fileDescriptor, OsConstants.SHUT_RDWR) }
        runCatching { socket.close() }
        scope.cancel()
        onClosed(this)
    }

    companion object {
        const val RATE = 48_000
        private val offers = AtomicLong()

        fun offer(token: Long, onReady: (OpenHcCallAudio) -> Unit, onMic: (OpenHcCallAudio, ByteArray) -> Unit,
                  onClosed: (OpenHcCallAudio) -> Unit): OpenHcCallAudio? {
            if (!RustCoreBridge.nativeCallAudioArmed(token)) return null
            val pair = runCatching { ParcelFileDescriptor.createSocketPair() }.getOrNull() ?: return null
            val socket = pair[0]
            val offered = pair[1].use { RustCoreBridge.nativeOfferCallAudio(token, offers.incrementAndGet(), RATE, it.detachFd()) }
            if (!offered) {
                socket.close()
                return null
            }
            return OpenHcCallAudio(socket, onReady, onMic, onClosed)
        }
    }
}
