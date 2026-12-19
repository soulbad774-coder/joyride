package inc.`fun`.joyride.skydive

import android.content.*
import android.media.projection.MediaProjection
import android.media.AudioManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.os.*
import android.util.Log
import inc.`fun`.joyride.ChatLogin
import inc.`fun`.joyride.MainActivity
import kotlinx.coroutines.*
import org.webrtc.audio.JavaAudioDeviceModule
import org.json.JSONObject
import org.json.JSONArray
import org.webrtc.*
import org.webrtc.PeerConnection.*
import org.webrtc.RtpTransceiver.RtpTransceiverDirection.*
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

internal open class PeerEvents : Observer {
    val gathered = CompletableDeferred<Unit>()
    override fun onIceGatheringChange(state: IceGatheringState) {
        Log.i("Jarvis", "ICE gathering state=$state")
        if (state == IceGatheringState.COMPLETE) gathered.complete(Unit)
    }
    override fun onIceConnectionChange(state: IceConnectionState) {}
    override fun onIceConnectionReceivingChange(value: Boolean) {}
    override fun onIceCandidate(candidate: IceCandidate) {}
    override fun onIceCandidatesRemoved(candidates: Array<IceCandidate>) {}
    override fun onSignalingChange(state: SignalingState) {}
    override fun onAddStream(stream: MediaStream) {}
    override fun onRemoveStream(stream: MediaStream) {}
    override fun onDataChannel(channel: DataChannel) {}
    override fun onRenegotiationNeeded() {}
}

internal class Description : SdpObserver {
    private val result = CompletableDeferred<SessionDescription?>()
    override fun onCreateSuccess(value: SessionDescription) { result.complete(value) }
    override fun onSetSuccess() { result.complete(null) }
    override fun onCreateFailure(message: String) { result.completeExceptionally(IllegalStateException(message)) }
    override fun onSetFailure(message: String) { result.completeExceptionally(IllegalStateException(message)) }
    suspend fun await() = withTimeout(10_000) { result.await() }
}

internal class SkydivePeer(private val owner: SkydiveForeground, private val task: String,
    private val permission: Intent, private var size: Pair<Int, Int>) : AutoCloseable {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "Jarvis-WebRTC") }.asCoroutineDispatcher()
    private val scope = CoroutineScope(worker + SupervisorJob())
    private val login = ChatLogin(owner)
    private val voice = task.isEmpty()
    private val ink = true
    private var egl: EglBase? = null
    private var factory: PeerConnectionFactory? = null
    private var pc: PeerConnection? = null
    private var video: VideoSource? = null
    private var track: VideoTrack? = null
    private var audio: AudioSource? = null
    private var audioDevice: JavaAudioDeviceModule? = null
    private var mic: AudioTrack? = null
    private var audioManager: AudioManager? = null
    private var previousAudioMode: Int? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private val firstMicFrameLogged = AtomicBoolean(false)
    private val channelOpened = CompletableDeferred<Unit>()
    private val interactionConnected = CompletableDeferred<Unit>()
    private val disconnectedTimeout = Runnable { if (!closed) finish("WebRTC peer remained disconnected") }
    private var texture: SurfaceTextureHelper? = null
    private var capture: ScreenCapturerAndroid? = null
    @Volatile private var channel: DataChannel? = null
    @Volatile private var exchange: SkydiveSignaling? = null
    @Volatile private var closed = false
    @Volatile private var live = false
    @Volatile private var geminiSessionId = ""
    @Volatile private var commandBatch = 0
    private val calls = SkydiveCalls(owner, ::send, ::activate, { outcome ->
        when (outcome) {
            SkydiveCalls.Outcome.FINISHED -> finish(null)
            SkydiveCalls.Outcome.FAILED -> finish("Session declined or interrupted")
            SkydiveCalls.Outcome.ACCESS_DENIED -> finish("Skydive access denied", denied = true)
        }
    }, owner::dispatch)
    private fun finish(reason: String?, denied: Boolean = false) {
        val failure = IllegalStateException(reason ?: "Session ended")
        if (!channelOpened.isCompleted) channelOpened.completeExceptionally(failure)
        if (!interactionConnected.isCompleted) interactionConnected.completeExceptionally(failure)
        main.post { if (!closed) owner.end(reason, accessDenied = denied) }
    }
    private fun send(text: String) {
        if (closed) return
        scope.launch {
            if (closed) return@launch
            try {
                val message = JSONObject(text)
                when (message.optString("type")) {
                    "computer.command.results" -> {
                        val results = message.optJSONArray("results") ?: JSONArray()
                        for (i in 0 until results.length()) {
                            val result = results.getJSONObject(i)
                            val response = JSONObject()
                                .put("event_type", "function_result")
                                .put("call_id", result.getString("command_id"))
                                .put("name", "computer_action")
                                .put("is_error", result.optString("status") != "succeeded")
                                .put("result", JSONObject()
                                    .put("status", result.optString("status"))
                                    .put("message", if (result.optString("status") == "succeeded") "Action completed" else "Action was not completed"))
                            sendGemini(response)
                        }
                    }
                    "session.close" -> sendGemini(JSONObject().put("event_type", "interaction.complete"))
                    "tool.result.submit" -> sendGemini(JSONObject()
                        .put("event_type", "function_result")
                        .put("call_id", message.optString("call_id"))
                        .put("name", "computer_action").put("is_error", true)
                        .put("result", JSONObject().put("error", "Unsupported tool")))
                    else -> sendGemini(message)
                }
            } catch (e: Exception) {
                Log.w("Jarvis", "Could not send Gemini event: " + e.javaClass.simpleName)
                finish("Gemini connection lost")
            }
        }
    }

    private fun sendGemini(message: JSONObject) {
        val bytes = message.toString().toByteArray(Charsets.UTF_8)
        if (bytes.size > 65536 || channel?.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false)) != true)
            finish("Gemini connection lost")
    }

    private fun onGeminiMessage(data: String) {
        val event = JSONObject(data)
        when (event.optString("event_type")) {
            "interaction.connected" -> {
                Log.i("Jarvis", "Gemini interaction.connected received")
                interactionConnected.complete(Unit)
                calls.post("event", JSONObject()
                    .put("type", "session.created")
                    .put("session", JSONObject().put("id", geminiSessionId)).toString())
            }
            "function_call" -> {
                if (event.optString("name") != "computer_action") {
                    finish("Gemini requested an unsupported tool")
                    return
                }
                val callId = event.optString("call_id")
                val args = event.optJSONObject("arguments") ?: JSONObject()
                val stamp = owner.latestFrameStamp
                if (callId.isBlank() || stamp <= 0L) {
                    sendGemini(JSONObject().put("event_type", "function_result")
                        .put("call_id", callId).put("name", "computer_action").put("is_error", true)
                        .put("result", JSONObject().put("error", "No current screen frame is available")))
                    return
                }
                val command = geminiCommand(args)
                if (command == null) {
                    sendGemini(JSONObject().put("event_type", "function_result")
                        .put("call_id", callId).put("name", "computer_action").put("is_error", true)
                        .put("result", JSONObject().put("error", "Unsupported or invalid action")))
                    return
                }
                val update = JSONObject().put("op", "ready").put("command_id", callId)
                    .put("command", command).put("input_video_capture_ntp_ms", stamp)
                val batch = JSONObject().put("type", "computer.commands")
                    .put("batch_seq", commandBatch++).put("updates", JSONArray().put(update))
                calls.post("event", batch.toString())
            }
            "output.interrupted" -> calls.post("interrupt")
            "interaction.status_update" -> {
                when (event.optString("status")) {
                    "failed", "cancelled" -> finish("Gemini session ended")
                    "completed" -> calls.post("event", JSONObject()
                        .put("type", "closed").put("reason", "server_closed").toString())
                }
            }
            "interaction.completed", "interaction.cancelled" -> calls.post("event", JSONObject()
                .put("type", "closed").put("reason", "server_closed").toString())
            "interaction.requires_reconnection" -> finish("Gemini needs to reconnect. Tap Start again.")
            "error" -> {
                val detail = event.optJSONObject("error")?.optString("message").orEmpty()
                Log.e("Jarvis", "Gemini DataChannel error: " + detail.take(400))
                finish(if (detail.contains("quota", true)) "Gemini quota reached: " + detail.take(180)
                    else "Gemini session error: " + detail.take(180))
            }
            else -> Unit
        }
    }

    private fun geminiCommand(args: JSONObject): JSONObject? {
        val action = args.optString("action")
        return when (action) {
            "move", "drag_move" -> {
                if (!args.has("x") || !args.has("y")) return null
                JSONObject().put("type", "computer.move")
                    .put("x", JSONObject().put("absolute", args.getInt("x")))
                    .put("y", JSONObject().put("absolute", args.getInt("y")))
            }
            "click", "right_click" -> JSONObject().put("type", "computer.click")
                .put("button", if (action == "right_click") "right" else args.optString("button", "left"))
            "drag_start" -> JSONObject().put("type", "computer.drag").put("button", "left")
            "drag_end" -> JSONObject().put("type", "computer.release")
            "scroll" -> JSONObject().put("type", "computer.scroll")
                .put("dx", args.optInt("dx")).put("dy", args.optInt("dy"))
            "type_text" -> JSONObject().put("type", "computer.text").put("text", args.optString("text"))
            "press_key" -> JSONObject().put("type", "computer.press").put("key", args.optString("key"))
            "wait" -> JSONObject().put("type", "computer.sleep").put("ms", args.optInt("ms"))
            "label" -> JSONObject().put("type", "computer.label").put("text", args.optString("text"))
            "stop" -> JSONObject().put("type", "computer.stop")
            "draw" -> JSONObject().put("type", "computer.ink")
                .put("tool", args.optString("tool", "pen2"))
                .put("points", args.optJSONArray("points") ?: JSONArray())
                .put("color", args.optString("color", "blue"))
                .put("size", args.optDouble("size", 4.0))
            "clear_annotations" -> JSONObject().put("type", "computer.annotations.clear")
            else -> null
        }
    }

    fun interrupt() = calls.post("interrupt")

    private val events = object : PeerEvents() {
        override fun onConnectionChange(state: PeerConnectionState) {
            Log.i("Jarvis", "PeerConnection state=$state")
            when (state) {
                PeerConnectionState.CONNECTED -> main.removeCallbacks(disconnectedTimeout)
                PeerConnectionState.DISCONNECTED -> main.post {
                    if (!closed) {
                        MainActivity.update("Connection interrupted. Reconnecting…")
                        main.removeCallbacks(disconnectedTimeout)
                        main.postDelayed(disconnectedTimeout, 8_000)
                    }
                }
                PeerConnectionState.FAILED -> finish("WebRTC peer connection FAILED")
                PeerConnectionState.CLOSED -> if (!closed) finish("WebRTC peer connection CLOSED")
                else -> Unit
            }
        }
        override fun onIceConnectionChange(state: IceConnectionState) {
            Log.i("Jarvis", "ICE state=$state")
            if (state == IceConnectionState.FAILED) finish("WebRTC ICE connection FAILED")
        }
    }
    private val listener = object : DataChannel.Observer {
        override fun onBufferedAmountChange(previous: Long) {}
        override fun onStateChange() {
            val state = channel?.state() ?: return
            Log.i("Jarvis", "DataChannel(events) state=$state")
            when (state) {
                DataChannel.State.OPEN -> channelOpened.complete(Unit)
                DataChannel.State.CLOSED -> if (!closed) finish("WebRTC events DataChannel CLOSED")
                DataChannel.State.CLOSING -> if (!closed) main.post {
                    MainActivity.update("Closing Gemini data channel…")
                }
                else -> Unit
            }
        }
        override fun onMessage(buffer: DataChannel.Buffer) {
            if (buffer.binary || buffer.data.remaining() > 65536) return finish("Invalid message")
            val data = Charsets.UTF_8.decode(buffer.data).toString()
            try { onGeminiMessage(data) } catch (e: Exception) {
                Log.w("Jarvis", "Invalid Gemini event: " + e.javaClass.simpleName)
                finish("Invalid Gemini event")
            }
        }
    }

    fun start() {
        scope.launch {
            var stage = "WebRTC"
            try {
                initialize(owner)
                val context = EglBase.create().also { egl = it }.eglBaseContext
                val encoder = SkydiveVideo(context, { owner.generation }, { epoch, stamp, w, h ->
                    if (live && !closed) main.post {
                        if (!closed && owner.frame(epoch, stamp, w, h)) calls.post("frame", JSONObject()
                            .put("input_window", epoch).put("frame_id", stamp).put("input_video_capture_ntp_ms", stamp)
                            .put("width", w).put("height", h))
                    }
                }, { finish("Video encoding failed") })
                stage = "H.264"
                check(encoder.supportedCodecs.isNotEmpty())
                val builder = PeerConnectionFactory.builder().setVideoEncoderFactory(encoder)
                    .setVideoDecoderFactory(HardwareVideoDecoderFactory(context))
                val device = if (voice) {
                    JavaAudioDeviceModule.builder(owner.applicationContext)
                        .setUseHardwareAcousticEchoCanceler(
                            JavaAudioDeviceModule.isBuiltInAcousticEchoCancelerSupported())
                        .setUseHardwareNoiseSuppressor(
                            JavaAudioDeviceModule.isBuiltInNoiseSuppressorSupported())
                        .setSamplesReadyCallback { samples ->
                            if (firstMicFrameLogged.compareAndSet(false, true)) {
                                Log.i("Jarvis", "First microphone PCM frame: rate=${samples.sampleRate}Hz channels=${samples.channelCount} bytes=${samples.data.size}")
                            }
                        }
                        .setAudioRecordStateCallback(object : JavaAudioDeviceModule.AudioRecordStateCallback {
                            override fun onWebRtcAudioRecordStart() {
                                Log.i("Jarvis", "Microphone AudioRecord started")
                            }
                            override fun onWebRtcAudioRecordStop() {
                                Log.i("Jarvis", "Microphone AudioRecord stopped")
                            }
                        })
                        .setAudioTrackStateCallback(object : JavaAudioDeviceModule.AudioTrackStateCallback {
                            override fun onWebRtcAudioTrackStart() {
                                Log.i("Jarvis", "First remote audio playout started")
                            }
                            override fun onWebRtcAudioTrackStop() {
                                Log.i("Jarvis", "Remote audio playout stopped")
                            }
                        })
                        .setAudioRecordErrorCallback(object : JavaAudioDeviceModule.AudioRecordErrorCallback {
                            override fun onWebRtcAudioRecordInitError(errorMessage: String) {
                                Log.e("Jarvis", "Microphone init error: $errorMessage")
                                finish("Microphone initialization failed: $errorMessage")
                            }
                            override fun onWebRtcAudioRecordStartError(
                                errorCode: JavaAudioDeviceModule.AudioRecordStartErrorCode,
                                errorMessage: String
                            ) {
                                Log.e("Jarvis", "Microphone start error $errorCode: $errorMessage")
                                finish("Microphone could not start: $errorMessage")
                            }
                            override fun onWebRtcAudioRecordError(errorMessage: String) {
                                Log.e("Jarvis", "Microphone error: $errorMessage")
                                finish("Microphone error: $errorMessage")
                            }
                        })
                        .setAudioTrackErrorCallback(object : JavaAudioDeviceModule.AudioTrackErrorCallback {
                            override fun onWebRtcAudioTrackInitError(errorMessage: String) {
                                Log.e("Jarvis", "Speaker init error: $errorMessage")
                                finish("Audio output initialization failed: $errorMessage")
                            }
                            override fun onWebRtcAudioTrackStartError(
                                errorCode: JavaAudioDeviceModule.AudioTrackStartErrorCode,
                                errorMessage: String
                            ) {
                                Log.e("Jarvis", "Speaker start error $errorCode: $errorMessage")
                                finish("Audio output could not start: $errorMessage")
                            }
                            override fun onWebRtcAudioTrackError(errorMessage: String) {
                                Log.e("Jarvis", "Speaker error: $errorMessage")
                                finish("Audio output error: $errorMessage")
                            }
                        })
                        .createAudioDeviceModule()
                } else null
                audioDevice = device
                if (device != null) builder.setAudioDeviceModule(device)
                val f = builder.createPeerConnectionFactory()
                factory = f
                val peer = checkNotNull(f.createPeerConnection(RTCConfiguration(listOf(PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer())).apply {
                    sdpSemantics = SdpSemantics.UNIFIED_PLAN
                    bundlePolicy = BundlePolicy.MAXBUNDLE
                    tcpCandidatePolicy = TcpCandidatePolicy.DISABLED
                }, events))
                pc = peer
                if (voice) acquireAudioFocus()
                peer.setAudioPlayout(true)
                peer.setAudioRecording(false)
                if (voice) {
                    val source = f.createAudioSource(MediaConstraints()).also { audio = it }
                    mic = f.createAudioTrack("mic", source).apply { setEnabled(false) }
                    peer.addTransceiver(mic, RtpTransceiver.RtpTransceiverInit(SEND_RECV))
                } else peer.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO,
                    RtpTransceiver.RtpTransceiverInit(SEND_ONLY))
                val source = f.createVideoSource(true).also { video = it }
                source.adaptOutputFormat(size.first, size.second, SkydiveVideo.MAX_FPS)
                track = f.createVideoTrack("screen", source)
                val sender = peer.addTransceiver(track, RtpTransceiver.RtpTransceiverInit(SEND_ONLY)).sender
                SkydiveVideo.configure(sender)
                channel = peer.createDataChannel("events", DataChannel.Init())
                channel!!.registerObserver(listener)
                stage = "Offer"
                val offer = Description().also { peer.createOffer(it, MediaConstraints()) }.await()!!
                Description().also { peer.setLocalDescription(it, offer) }.await()
                withTimeout(12_000) { events.gathered.await() }
                val sdp = peer.localDescription.description
                val candidateCount = Regex("a=candidate:").findAll(sdp).count()
                Log.i("Jarvis", "Local offer SDP bytes=${sdp.toByteArray().size} ICE candidates=$candidateCount")
                check(sdp.contains("H264/"))
                if (closed) return@launch
                stage = "Sign-in or signaling"
                val answer = withContext(Dispatchers.IO) {
                    val signal = SkydiveSignaling({ login.access(false) }, SystemClock::elapsedRealtime,
                        owner.handshake, Dispatchers.IO.asExecutor()).also { exchange = it }
                    if (closed) error("Stopped")
                    signal.answer(sdp, ink)
                }
                if (closed) return@launch
                stage = "Answer"
                geminiSessionId = answer.id()
                calls.post("start", JSONObject().put("id", answer.id()).put("task", task).put("ink", ink))
                Description().also { peer.setRemoteDescription(it,
                    SessionDescription(SessionDescription.Type.ANSWER, answer.sdp())) }.await()
                stage = "events DataChannel open"
                withTimeout(20_000) { channelOpened.await() }
                stage = "Gemini interaction.connected"
                withTimeout(20_000) { interactionConnected.await() }
                Log.i("Jarvis", "Gemini Live transport handshake complete")
            } catch (e: SkydiveSignaling.Status) {
                Log.e("Jarvis", e.message ?: "Gemini HTTP error")
                finish(e.message ?: "Gemini HTTP ${e.code} ${e.category}", e.accessDenied())
            } catch (e: SkydiveSignaling.Cancelled) {
                Log.i("Jarvis", "Gemini signaling cancelled")
            } catch (e: Exception) {
                if (!closed) {
                    Log.e("Jarvis", "$stage failed: ${e.message ?: e.javaClass.simpleName}", e)
                    finish("$stage failed: ${e.message ?: e.javaClass.simpleName}")
                }
            }
        }
    }

    // Serialize with activation and shutdown. Resize the existing projection
    // rather than consuming the single-use screen sharing grant again.
    fun resize(next: Pair<Int, Int>) {
        scope.launch {
            if (closed || next == size) return@launch
            size = next
            try {
                video?.adaptOutputFormat(next.first, next.second, SkydiveVideo.MAX_FPS)
                capture?.changeCaptureFormat(next.first, next.second, SkydiveVideo.MAX_FPS)
            } catch (_: Exception) { finish("Screen resize failed") }
        }
    }

    private fun acquireAudioFocus() {
        if (!voice || audioFocusRequest != null) return
        val manager = owner.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val oldMode = manager.mode
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build())
            .setOnAudioFocusChangeListener { change ->
                if (change == AudioManager.AUDIOFOCUS_LOSS && !closed)
                    finish("Android audio focus was lost")
            }
            .setAcceptsDelayedFocusGain(false)
            .build()
        if (manager.requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
            throw IllegalStateException("Android did not grant audio focus")
        audioManager = manager
        previousAudioMode = oldMode
        audioFocusRequest = request
        manager.mode = AudioManager.MODE_IN_COMMUNICATION
        Log.i("Jarvis", "Audio focus granted; communication audio mode enabled")
    }

    private fun activate() {
        if (closed) return
        scope.launch {
            try {
                if (closed) return@launch
                val capturer = ScreenCapturerAndroid(permission, object : MediaProjection.Callback() {
                    override fun onStop() = finish(null)
                    override fun onCapturedContentResize(width: Int, height: Int) {
                        main.post { if (!closed) owner.observe() }
                    }
                })
                val helper = SurfaceTextureHelper.create("Skydive-screen", egl!!.eglBaseContext)
                texture = helper
                val sink = video!!.capturerObserver
                capturer.initialize(helper, owner, object : CapturerObserver by sink {
                    override fun onFrameCaptured(frame: VideoFrame) {
                        if (live && !closed && owner.generation >= 0) sink.onFrameCaptured(frame)
                    }
                })
                capture = capturer
                live = true
                capturer.startCapture(size.first, size.second, SkydiveVideo.MAX_FPS)
                if (voice && !closed) {
                    acquireAudioFocus()
                    pc!!.setAudioRecording(true)
                    mic!!.setEnabled(true)
                }
                main.post { if (!closed) owner.connected(voice) }
            } catch (_: Exception) { finish("Screen capture failed") }
        }
    }

    override fun close() {
        if (channel?.state() == DataChannel.State.OPEN) {
            runCatching {
                val bytes = JSONObject().put("event_type", "interaction.complete").toString()
                    .toByteArray(Charsets.UTF_8)
                channel?.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false))
            }
        }
        closed = true
        live = false
        main.removeCallbacks(disconnectedTimeout)
        exchange?.close()
        calls.close()
        runCatching {
            val manager = audioManager
            val request = audioFocusRequest
            if (manager != null && request != null)
                manager.abandonAudioFocusRequest(request)
            if (manager != null && manager.mode == AudioManager.MODE_IN_COMMUNICATION)
                manager.mode = previousAudioMode ?: AudioManager.MODE_NORMAL
            audioFocusRequest = null
            audioManager = null
            Log.i("Jarvis", "Audio focus released and routing mode restored")
        }.onFailure { Log.w("Jarvis", "Audio focus cleanup failed", it) }
        scope.launch {
            mic?.setEnabled(false)
            pc?.setAudioRecording(false)
            runCatching { capture?.stopCapture() }
            capture?.dispose()
            channel?.unregisterObserver()
            channel?.dispose()
            channel = null
            pc?.dispose()
            track?.dispose()
            mic?.dispose()
            audio?.dispose()
            video?.dispose()
            texture?.dispose()
            factory?.dispose()
            audioDevice?.release()
            audioDevice = null
            egl?.release()
            worker.close()
        }
    }

    companion object {
        private var initialized = false
        @Synchronized private fun initialize(context: Context) {
            if (initialized) return
            PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                .setEnableInternalTracer(false).createInitializationOptions())
            initialized = true
        }
    }
}
