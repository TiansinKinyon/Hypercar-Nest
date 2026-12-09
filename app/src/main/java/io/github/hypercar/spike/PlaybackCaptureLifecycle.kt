package io.github.hypercar.spike

internal data class PlaybackUidRule(
    val uid: Int, val exclude: Boolean, val usage: Int? = null, val excludeUsage: Boolean = false,
    val extraExcludedUsages: Set<Int> = emptySet(),
)

internal fun playbackAppRules(uid: Int, navigationUsage: Int, split: Boolean, assistantUsage: Int? = null): List<PlaybackUidRule> {
    require(uid >= 10000) { "application audio requires an application UID" }
    return if (split) listOf(
        PlaybackUidRule(uid, false, navigationUsage, excludeUsage = true, extraExcludedUsages = setOfNotNull(assistantUsage)),
        PlaybackUidRule(uid, false, navigationUsage),
    ) + listOfNotNull(assistantUsage?.let { PlaybackUidRule(uid, false, it) })
    else listOf(PlaybackUidRule(uid, false))
}
internal fun playbackUidRules(navigationUid: Int): List<PlaybackUidRule> {
    require(navigationUid > 0) { "navigation UID must identify an installed application" }
    return listOf(PlaybackUidRule(navigationUid, true), PlaybackUidRule(navigationUid, false))
}

internal class PlaybackCaptureInput<R : Any>(val record: R, private val release: () -> Unit) {
    fun close() = release()
}

/** Own resources as soon as they are acquired; all startup failures share this rollback. */
internal class PlaybackCaptureCleanup {
    private var released = false
    private val actions = ArrayDeque<() -> Unit>()
    @Synchronized fun own(close: () -> Unit) {
        if (released) {
            runCatching(close)
            error("capture startup already retired")
        }
        actions.addFirst(close)
    }
    fun close() {
        val pending = synchronized(this) {
            if (released) return
            released = true
            actions.toList().also { actions.clear() }
        }
        pending.forEach { runCatching(it) }
    }
}
