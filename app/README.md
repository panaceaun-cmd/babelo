# Super Translation Panacea — pinch-to-translate any audio/video (Android 11+, minSdk 30)
Gesture: 3 fingers converge to center -> toggles live dubbing + subtitles.
Setup: build in Android Studio, add engines (Stt/Translator/Tts), grant overlay + accessibility + capture.
Limits: DRM apps (Netflix etc.) and apps that opt out of capture are silent to AudioPlaybackCapture.
Live playback cannot be translated *ahead* of itself: dub lags ~2-3 s behind each phrase; use PREBUFFER + pause-on-underrun
via MediaController. True zero-lag look-ahead works only for files/links the app can read (shared voice messages, downloads).

## Replay mode (current)
Phrase ends -> source paused -> STT/translate/TTS -> seek to phrase start, original muted via STREAM_MUSIC=0,
translated voice on VOICE_CALL stream + new subtitles -> seek to phrase end -> original continues.
Needs: Notification access (MediaBridge) so the app can pause/seek/play the active player.
Works only where the player exposes a MediaSession with SEEK_TO (YouTube, most players). Live streams: dub only.
Each phrase costs a pause = STT+MT+TTS latency (~1-2 s on-device with small models).

## Update 3
SubtitleOverlay (bottom subtitles + start warning), settings screen with source/target language,
single-use MediaProjection consent handled (re-asked automatically via MainActivity when needed).
Still to plug in: Stt / Translator / Tts implementations (Whisper, NLLB, Piper or cloud API).
