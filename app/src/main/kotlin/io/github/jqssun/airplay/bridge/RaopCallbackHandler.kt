package io.github.jqssun.airplay.bridge

interface RaopCallbackHandler {
    fun onVideoData(data: ByteArray, ntpTimeNs: Long, isH265: Boolean, runId: Long)
    fun onAudioFormat(ct: Int, spf: Int, usingScreen: Boolean, audioId: Long)
    fun onAudioDataStarted(audioId: Long)
    fun onVideoSize(srcW: Float, srcH: Float, w: Float, h: Float, runId: Long)
    // airplay volume in dB: -30..0, -144 = mute
    fun onClientVolume(db: Float)
    // /info initialVolume
    fun onClientVolumeQuery(): Float
    fun onAudioTeardown()
    fun onConnectionInit()
    fun onConnectionDestroy()
    fun onSenderReplaced()
    fun onConnectionReset(reason: Int)
    fun onDisplayPin(pin: String)
    fun onMetadata(data: ByteArray)
    fun onCoverArt(data: ByteArray)
    fun onProgress(start: Long, curr: Long, end: Long)
    fun onDacpId(dacpId: String, activeRemote: String)
    fun onMirrorRunning(running: Boolean, runId: Long)
    fun onMirrorError(runId: Long, reason: Int)
    // video (hls), distinct from mirroring and raop audio
    fun onVideoPreparing(playId: Long)
    fun onVideoPlaylistRemove(playId: Long) {}
    fun onVideoPlay(location: String, startPositionSeconds: Float, playId: Long)
    fun onVideoScrub(positionSeconds: Float)
    fun onVideoRate(rate: Float)
    fun onVideoStop(playId: Long)
    // fired per sender GET /playback-info poll; polling starts before /play
    fun onVideoSessionPoll()
}
