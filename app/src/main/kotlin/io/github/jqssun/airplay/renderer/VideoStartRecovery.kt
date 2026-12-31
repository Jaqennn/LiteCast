package io.github.jqssun.airplay.renderer

/** Caller serializes all methods and scheduled tasks with the renderer lock. */
internal class VideoStartRecovery<T>(
    private val schedule: (Long, () -> Unit) -> Unit,
    private val recover: (List<T>) -> Unit,
    private val failedAttempt: () -> Unit,
    private val exhausted: () -> Unit,
    private val maxBytes: Int = 4 * 1024 * 1024,
    private val maxFrames: Int = 180,
    private val maxAttempts: Int = 3,
    private val onError: (Exception) -> Unit = {},
    private val nextDelayMs: () -> Long = { DEFAULT_RETRY_DELAY_MS },
) {
    private val frames = ArrayList<T>()
    private var bytes = 0
    private var paramSets: T? = null
    private var paramSetsBytes = 0
    private var hasIdr = false
    private var overflowed = false
    private var retainedMode = false
    private var generation = 0L
    private var attempts = 0
    var pending = false; private set
    val isRetainedMode: Boolean get() = retainedMode

    /** Cancels a pending retained-mode timer when a fresh IDR arrives immediately. */
    fun yieldPendingToFreshKeyframe() {
        if (pending && retainedMode) {
            generation++
            pending = false
        }
    }

    // The first item must contain a keyframe/configuration; retain it for retries
    // even when the sender sends no new frames while its screen is static.
    fun begin(frame: T, size: Int) {
        cancel()
        pending = true
        retainedMode = false
        if (append(frame, size)) scheduleNext(generation, DEFAULT_RETRY_DELAY_MS)
    }

    /**
     * Retains pre-first-frame input so a hardware decoder failure before first output can
     * replay the initial [SPS/PPS] + IDR + contiguous P-frame prefix without waiting for a new IDR.
     */
    fun retain(frame: T, size: Int, hasParamSet: Boolean, hasIdrSlice: Boolean) {
        if (hasParamSet && !hasIdrSlice) {
            if (size <= maxBytes) {
                paramSets = frame
                paramSetsBytes = size
            }
            return
        }

        if (hasIdrSlice) {
            val prepend = if (!hasParamSet) paramSets else null
            val prependSize = if (prepend != null) paramSetsBytes else 0
            if (prependSize + size > maxBytes) {
                if (!pending) {
                    frames.clear()
                    bytes = 0
                    hasIdr = false
                    overflowed = true
                }
                return
            }

            frames.clear()
            bytes = 0
            hasIdr = false
            overflowed = false

            if (hasParamSet) {
                paramSets = null
                paramSetsBytes = 0
            }
            if (prepend != null) {
                frames.add(prepend)
                bytes += prependSize
            }
            frames.add(frame)
            bytes += size
            hasIdr = true
            return
        }

        // Non-IDR (P/B) frame: append contiguously while under limits; stop appending once
        // capped so replay never feeds a gapped P-frame sequence.
        if (!hasIdr || overflowed) return
        if (size > maxBytes - bytes || frames.size >= maxFrames) {
            overflowed = true
            return
        }
        frames.add(frame)
        bytes += size
    }

    fun hasRetainedKeyframe(): Boolean = hasIdr && frames.isNotEmpty()

    fun hasRetainedData(): Boolean = hasIdr || paramSets != null || frames.isNotEmpty()

    /** Starts or continues recovery using the already-retained pre-first-frame GOP. */
    fun beginFromRetained(delayMs: Long): Boolean {
        if (!hasRetainedKeyframe()) return false
        if (attempts >= maxAttempts) {
            cancel()
            exhausted()
            return false
        }
        generation++
        pending = true
        retainedMode = true
        scheduleNext(generation, delayMs)
        return true
    }

    /** Clears retained pre-first-frame data and closes recovery once the first frame is emitted. */
    fun onFirstFrameEmitted() {
        cancel()
    }

    fun append(frame: T, size: Int): Boolean {
        if (!pending) return false
        if (retainedMode) {
            if (!hasIdr || overflowed) return false
            if (size > maxBytes - bytes || frames.size >= maxFrames) {
                overflowed = true
                return false
            }
            frames.add(frame)
            bytes += size
            return true
        }
        if (size > maxBytes - bytes || frames.size >= maxFrames) {
            cancel()
            exhausted()
            return false
        }
        frames.add(frame)
        bytes += size
        return true
    }

    fun cancel() {
        generation++
        pending = false
        retainedMode = false
        attempts = 0
        clearRetainedBuffer()
    }

    private fun clearRetainedBuffer() {
        frames.clear()
        bytes = 0
        paramSets = null
        paramSetsBytes = 0
        hasIdr = false
        overflowed = false
    }

    private fun scheduleNext(token: Long, delayMs: Long) {
        schedule(delayMs) {
            if (token == generation && pending) {
                val snapshot = frames.toList()
                if (snapshot.isEmpty()) {
                    cancel()
                    return@schedule
                }
                attempts++
                val isRetained = retainedMode
                try {
                    recover(snapshot)
                    if (token == generation) {
                        pending = false
                        if (!isRetained) {
                            clearRetainedBuffer()
                            attempts = 0
                        }
                    }
                } catch (e: Exception) {
                    if (token != generation) return@schedule
                    onError(e)
                    failedAttempt()
                    if (token != generation) return@schedule
                    if (attempts < maxAttempts) {
                        scheduleNext(token, nextDelayMs())
                    } else {
                        cancel()
                        exhausted()
                    }
                }
            }
        }
    }

    companion object {
        const val DEFAULT_RETRY_DELAY_MS = 300L
    }
}
