package com.music2ktv.data.audio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.music2ktv.engine.dsp.MonitorDsp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException

data class MicrophoneInput(
    val id: Int,
    val label: String,
    val bluetooth: Boolean,
)

data class MicrophoneState(
    val devices: List<MicrophoneInput> = emptyList(),
    val selectedId: Int? = null,
    val running: Boolean = false,
    val gain: Float = 0.35f,
    val reverb: Boolean = false,
    val error: String? = null,
)

/** 返听仅限应用前台；设备移除和 Activity 进入后台时停止，不保存启用状态。 */
class MicrophoneMonitor(
    private val context: Context,
    private val scope: CoroutineScope,
) {
    private val manager = context.getSystemService(AudioManager::class.java)
    private val _state = MutableStateFlow(MicrophoneState())
    val state = _state.asStateFlow()
    private var job: Job? = null
    private var closed = false
    private val deviceCallback =
        object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = refresh()

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                if (removedDevices.any { it.id == _state.value.selectedId }) {
                    stop()
                    _state.update { it.copy(selectedId = null, error = "麦克风已断开，返听已停止") }
                }
                refresh()
            }
        }

    @Volatile private var generation = 0L
    private val lock = Mutex()

    @Volatile private var recorder: AudioRecord? = null

    @Volatile private var output: AudioTrack? = null

    init {
        manager.registerAudioDeviceCallback(deviceCallback, Handler(Looper.getMainLooper()))
        refresh()
    }

    fun select(id: Int?) {
        stop()
        _state.update { it.copy(selectedId = id, error = null) }
    }

    fun gain(value: Float) {
        _state.update { it.copy(gain = value.coerceIn(0f, 1f)) }
    }

    fun reverb(enabled: Boolean) {
        _state.update { it.copy(reverb = enabled) }
    }

    fun start() {
        if (closed) return
        if (_state.value.running) return
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            _state.update { it.copy(error = "需要麦克风权限，请按「开启实验返听」授权") }
            return
        }
        val selected = manager.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull { it.id == _state.value.selectedId }
        if (selected == null) {
            _state.update { it.copy(error = "请先选择一个可用输入设备") }
            return
        }
        val attempt = ++generation
        _state.update { it.copy(running = true, error = null) }
        job =
            scope.launch(Dispatchers.IO) {
                lock.withLock {
                    var record: AudioRecord? = null
                    var track: AudioTrack? = null
                    try {
                        currentCoroutineContext().ensureActive()
                        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                            throw SecurityException("麦克风权限已撤销")
                        }
                        val sampleRate = if (selected.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) 16_000 else 48_000
                        val inputMin = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                        val outputMin =
                            AudioTrack.getMinBufferSize(
                                sampleRate,
                                AudioFormat.CHANNEL_OUT_MONO,
                                AudioFormat.ENCODING_PCM_16BIT,
                            )
                        if (inputMin <= 0 || outputMin <= 0) throw IOException("设备不支持此采样格式")
                        val format = AudioFormat.Builder().setSampleRate(sampleRate).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        record =
                            AudioRecord
                                .Builder()
                                .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
                                .setAudioFormat(format.setChannelMask(AudioFormat.CHANNEL_IN_MONO).build())
                                .setBufferSizeInBytes(maxOf(inputMin, sampleRate / 50 * 2))
                                .build()
                        track =
                            AudioTrack
                                .Builder()
                                .setAudioAttributes(
                                    AudioAttributes
                                        .Builder()
                                        .setUsage(
                                            AudioAttributes.USAGE_MEDIA,
                                        ).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                        .build(),
                                ).setAudioFormat(format.setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                                .setBufferSizeInBytes(maxOf(outputMin, sampleRate / 50 * 2))
                                .setTransferMode(AudioTrack.MODE_STREAM)
                                .apply { if (Build.VERSION.SDK_INT >= 26) setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY) }
                                .build()
                        if (record.state != AudioRecord.STATE_INITIALIZED ||
                            track.state != AudioTrack.STATE_INITIALIZED
                        ) {
                            throw IOException("音频设备初始化失败")
                        }
                        if (!record.setPreferredDevice(selected)) throw IOException("系统不允许使用此输入，请改用 USB 麦克风")
                        recorder = record
                        output = track
                        currentCoroutineContext().ensureActive()
                        record.startRecording()
                        track.play()
                        if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) throw IOException("麦克风未开始采集，可能被其他应用占用")
                        val samples = ShortArray(sampleRate / 100)
                        val dsp = MonitorDsp(sampleRate)
                        while (currentCoroutineContext().isActive) {
                            val count = record.read(samples, 0, samples.size, AudioRecord.READ_BLOCKING)
                            val routed = record.routedDevice
                            if (routed != null && routed.id != selected.id) throw IOException("系统未使用所选输入，请检查系统音频路由")
                            if (count <= 0) throw IOException("麦克风读取失败，请检查连接")
                            val settings = _state.value
                            dsp.process(samples, count, settings.gain, settings.reverb)
                            var written = 0
                            while (written < count && currentCoroutineContext().isActive) {
                                val size = track.write(samples, written, count - written, AudioTrack.WRITE_BLOCKING)
                                if (size <= 0) throw IOException("返听输出失败")
                                written += size
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (generation ==
                            attempt
                        ) {
                            _state.update {
                                it.copy(
                                    running = false,
                                    error =
                                        if (e is SecurityException) {
                                            "麦克风权限已撤销"
                                        } else {
                                            e.message
                                                ?: "返听启动失败"
                                        },
                                )
                            }
                        }
                    } finally {
                        runCatching { record?.stop() }
                        runCatching { track?.stop() }
                        record?.release()
                        track?.release()
                        if (recorder === record) recorder = null
                        if (output === track) output = null
                        if (generation == attempt) _state.update { it.copy(running = false) }
                    }
                }
            }
    }

    fun stop() {
        generation++
        job?.cancel()
        job = null
        runCatching { recorder?.stop() }
        runCatching { output?.pause() }
        _state.update { it.copy(running = false) }
    }

    fun close() {
        if (closed) return
        closed = true
        stop()
        manager.unregisterAudioDeviceCallback(deviceCallback)
    }

    private fun refresh() {
        val devices =
            manager.getDevices(AudioManager.GET_DEVICES_INPUTS).filter { it.type != AudioDeviceInfo.TYPE_TELEPHONY }.map {
                val type =
                    when (it.type) {
                        AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET -> "USB"
                        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "蓝牙 · 高延迟"
                        AudioDeviceInfo.TYPE_BUILTIN_MIC -> "内置"
                        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "有线"
                        else -> "输入"
                    }
                MicrophoneInput(it.id, "$type · ${it.productName}", it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
            }
        _state.update { current ->
            current.copy(
                devices = devices,
                selectedId =
                    current.selectedId?.takeIf { id -> devices.any { it.id == id } } ?: devices.firstOrNull()?.id,
            )
        }
    }
}
