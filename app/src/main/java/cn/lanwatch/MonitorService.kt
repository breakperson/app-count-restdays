package cn.lanwatch

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import org.tensorflow.lite.support.image.TensorImage
import org.tensorflow.lite.task.core.BaseOptions
import org.tensorflow.lite.task.vision.detector.ObjectDetector
import java.io.File
import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

class MonitorService : LifecycleService() {
    private val analyzerExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lastPersonAt = AtomicLong(0L)
    private var personDetector: ObjectDetector? = null
    private var consecutivePersonFrames = 0
    @Volatile private var continuousRecordingEnabled = false
    private var capture: VideoCapture<Recorder>? = null
    private var recording: androidx.camera.video.Recording? = null
    private var activeRecordingFile: String? = null
    private var currentSegment: RecordingSegment? = null
    private val preRollSegments = ArrayDeque<RecordingSegment>()
    private val eventSegments = mutableListOf<File>()
    private var personEventActive = false
    private var finishEventAfterCurrentSegment = false
    private var shuttingDown = false
    private val mergeExecutor = Executors.newSingleThreadExecutor()
    private var lanServer: LanServer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private lateinit var recordingsDir: File
    private var analyzedFrameCount = 0

    private val recordingWatchdog = object : Runnable {
        override fun run() {
            val elapsed = SystemClock.elapsedRealtime() - lastPersonAt.get()
            if (continuousRecordingEnabled) {
                if (currentSegment != null) {
                    recording?.stop()
                } else if (recording == null) {
                    beginRecording(isContinuous = true)
                }
            } else {
                if (currentSegment == null && recording != null) {
                    recording?.stop()
                } else if (personEventActive && elapsed >= POST_ROLL_MS) {
                    if (currentSegment != null) {
                        recording?.stop()
                    } else if (recording == null) {
                        finishPersonEvent()
                    }
                } else if (currentSegment != null && recording != null &&
                    SystemClock.elapsedRealtime() - currentSegment!!.startedAt >= SEGMENT_DURATION_MS
                ) {
                    recording?.stop()
                } else if (recording == null) {
                    beginPreRollSegment()
                }
            }
            mainHandler.postDelayed(this, 1_000)
        }
    }

    private val recordingCleanup = object : Runnable {
        override fun run() {
            purgeExpiredRecordings()
            mainHandler.postDelayed(this, CLEANUP_INTERVAL_MS)
        }
    }

    private fun setContinuousRecording(enabled: Boolean) {
        continuousRecordingEnabled = enabled
        getSharedPreferences("monitor", Context.MODE_PRIVATE)
            .edit()
            .putBoolean("continuous_recording", enabled)
            .apply()
        lanServer?.setContinuousRecordingEnabled(enabled)
        if (enabled) {
            while (preRollSegments.isNotEmpty()) {
                val stale = preRollSegments.removeFirst().file
                if (!stale.delete()) Log.e(TAG, "Unable to remove stale pre-roll: ${stale.name}")
            }
            if (personEventActive) {
                if (currentSegment != null) {
                    finishEventAfterCurrentSegment = true
                    recording?.stop()
                } else {
                    finishPersonEvent()
                }
            }
            if (currentSegment != null) {
                recording?.stop()
            } else if (recording == null) {
                beginRecording(isContinuous = true)
            }
        } else if (recording != null) {
            recording?.stop()
        } else {
            beginPreRollSegment()
        }
        updateNotification(if (enabled) "连续录像已开启" else "连续录像已关闭，人员识别仍启用")
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, makeNotification("监控运行中，等待识别到人员"))
        wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LanWatch:Monitoring")
            .apply { acquire() }
        continuousRecordingEnabled = getSharedPreferences("monitor", Context.MODE_PRIVATE)
            .getBoolean("continuous_recording", false)
        recordingsDir = File(filesDir, "recordings").apply { mkdirs() }
        recordingsDir.listFiles()?.filter {
            it.extension == BUFFER_EXTENSION || it.extension == MERGE_EXTENSION
        }?.forEach { file ->
            if (!file.delete()) Log.e(TAG, "Unable to remove incomplete buffer: ${file.name}")
        }
        purgeExpiredRecordings()
        mainHandler.postDelayed(recordingCleanup, CLEANUP_INTERVAL_MS)
        lanServer = LanServer(
            port = 8765,
            token = getSharedPreferences("monitor", Context.MODE_PRIVATE).getString("token", "") ?: "",
            recordingsDir = recordingsDir,
            onStatus = { message -> updateNotification(message) },
            onContinuousRecordingChanged = { enabled ->
                mainHandler.post { setContinuousRecording(enabled) }
            },
            onStopRecording = {
                mainHandler.post {
                    setContinuousRecording(false)
                    if (personEventActive) {
                        if (currentSegment != null) {
                            personEventActive = false
                            finishEventAfterCurrentSegment = true
                        } else {
                            finishPersonEvent()
                        }
                    }
                    recording?.stop()
                }
            },
            initialContinuousRecordingEnabled = continuousRecordingEnabled
        ).also { it.start() }
        startCamera()
        mainHandler.post(recordingWatchdog)
    }

    override fun onDestroy() {
        shuttingDown = true
        mainHandler.removeCallbacks(recordingWatchdog)
        mainHandler.removeCallbacks(recordingCleanup)
        recording?.stop()
        lanServer?.close()
        wakeLock?.takeIf { it.isHeld }?.release()
        personDetector?.let { detector ->
            analyzerExecutor.execute { detector.close() }
            personDetector = null
        }
        analyzerExecutor.shutdown()
        mergeExecutor.shutdown()
        super.onDestroy()
    }

    private fun startCamera() {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            try {
                val provider = providerFuture.get()
                val detectorOptions = ObjectDetector.ObjectDetectorOptions.builder()
                    .setBaseOptions(BaseOptions.builder().setNumThreads(2).build())
                    .setScoreThreshold(PERSON_SCORE_THRESHOLD)
                    .setMaxResults(5)
                    .build()
                personDetector = ObjectDetector.createFromFileAndOptions(
                    this,
                    PERSON_MODEL,
                    detectorOptions
                )
                val recorder = Recorder.Builder()
                    .setQualitySelector(QualitySelector.from(Quality.SD))
                    .build()
                val videoCapture = VideoCapture.withOutput(recorder)
                val analysis = ImageAnalysis.Builder()
                    .setTargetResolution(android.util.Size(640, 480))
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                analysis.setAnalyzer(analyzerExecutor) { image ->
                    try {
                        analyzedFrameCount++
                        if (analyzedFrameCount % PERSON_DETECTION_FRAME_INTERVAL == 0) {
                            detectPerson(image)
                        }
                        if (analyzedFrameCount % PREVIEW_FRAME_INTERVAL == 0) {
                            lanServer?.publishJpeg(image.toJpeg())
                        }
                    } finally {
                        image.close()
                    }
                }
                provider.unbindAll()
                provider.bindToLifecycle(
                    this,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    videoCapture,
                    analysis
                )
                capture = videoCapture
                lanServer?.setCameraStatus("相机已启动，等待画面")
                updateNotification("相机已启动，等待识别到人员")
                if (!continuousRecordingEnabled) beginPreRollSegment()
            } catch (error: Exception) {
                Log.e(TAG, "Unable to start camera", error)
                personDetector?.close()
                personDetector = null
                lanServer?.setCameraStatus("人员识别或相机启动失败：${error.localizedMessage ?: "未知错误"}")
                updateNotification("人员识别或相机启动失败")
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun detectPerson(image: ImageProxy) {
        val detector = personDetector ?: return
        val bitmap = image.toUprightBitmap()
        try {
            val foundPerson = detector.detect(TensorImage.fromBitmap(bitmap)).any { detection ->
                detection.categories.any { category ->
                    category.label.equals("person", ignoreCase = true) &&
                        category.score >= PERSON_SCORE_THRESHOLD
                }
            }
            consecutivePersonFrames = if (foundPerson) consecutivePersonFrames + 1 else 0
            if (foundPerson) {
                lastPersonAt.set(SystemClock.elapsedRealtime())
            }
            if (consecutivePersonFrames >= REQUIRED_PERSON_DETECTIONS) {
                mainHandler.post { onPersonDetected() }
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun ImageProxy.toUprightBitmap(): Bitmap {
        val bitmap = toBitmap()
        val rotation = ((imageInfo.rotationDegrees % 360) + 360) % 360
        if (rotation == 0) return bitmap
        val matrix = Matrix().apply { postRotate(rotation.toFloat()) }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
            .also { if (it !== bitmap) bitmap.recycle() }
    }

    private fun beginRecording(isContinuous: Boolean) {
        val videoCapture = capture ?: return
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            updateNotification("缺少麦克风权限，无法录制声音")
            Log.e(TAG, "Recording was not started because RECORD_AUDIO permission is missing")
            return
        }
        val prefix = if (isContinuous) "continuous" else "person"
        val file = File(recordingsDir, "${prefix}_${System.currentTimeMillis()}.mp4")
        activeRecordingFile = file.name
        lanServer?.setActiveRecording(file.name)
        val options = FileOutputOptions.Builder(file).build()
        try {
            recording = videoCapture.output
                .prepareRecording(this, options)
                .withAudioEnabled()
                .start(ContextCompat.getMainExecutor(this)) { event ->
                    if (event is VideoRecordEvent.Finalize) {
                        lanServer?.clearActiveRecording(file.name)
                        activeRecordingFile = null
                        recording = null
                        if (event.hasError()) {
                            Log.e(TAG, "Recording failed: ${event.error}")
                            updateNotification("录像失败，请检查存储空间和麦克风")
                        } else {
                            updateNotification("含声音的录像已保存")
                        }
                        if (!shuttingDown && !continuousRecordingEnabled) {
                            beginPreRollSegment()
                        }
                    }
                }
        } catch (error: SecurityException) {
            lanServer?.clearActiveRecording(file.name)
            activeRecordingFile = null
            Log.e(TAG, "Microphone permission was denied while starting recording", error)
            updateNotification("无法访问麦克风，请重新授予权限")
            return
        } catch (error: IllegalStateException) {
            lanServer?.clearActiveRecording(file.name)
            activeRecordingFile = null
            Log.e(TAG, "Audio/video recording is not supported", error)
            updateNotification("当前设备无法启动音视频录像")
            return
        }
        updateNotification(if (isContinuous) "连续音视频录像中" else "识别到人员，正在录制音视频")
    }

    private data class RecordingSegment(
        val file: File,
        val startedAt: Long,
        var belongsToEvent: Boolean = false
    )

    private fun onPersonDetected() {
        if (continuousRecordingEnabled) return
        if (!personEventActive) {
            personEventActive = true
            eventSegments.clear()
            while (preRollSegments.isNotEmpty()) {
                eventSegments += preRollSegments.removeFirst().file
            }
            currentSegment?.belongsToEvent = true
            updateNotification("识别到人员，正在录制（含预录画面）")
        }
    }

    private fun beginPreRollSegment() {
        if (shuttingDown || continuousRecordingEnabled || recording != null || capture == null) return
        val videoCapture = capture ?: return
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            updateNotification("缺少麦克风权限，无法预录")
            Log.e(TAG, "Pre-recording was not started because RECORD_AUDIO permission is missing")
            return
        }
        val file = File(recordingsDir, "buffer_${System.currentTimeMillis()}.$BUFFER_EXTENSION")
        val segment = RecordingSegment(file, SystemClock.elapsedRealtime(), personEventActive)
        currentSegment = segment
        activeRecordingFile = file.name
        lanServer?.setActiveRecording(file.name)
        try {
            recording = videoCapture.output
                .prepareRecording(this, FileOutputOptions.Builder(file).build())
                .withAudioEnabled()
                .start(ContextCompat.getMainExecutor(this)) { event ->
                    if (event !is VideoRecordEvent.Finalize) return@start
                    lanServer?.clearActiveRecording(file.name)
                    activeRecordingFile = null
                    recording = null
                    currentSegment = null
                    if (event.hasError()) {
                        Log.e(TAG, "Pre-recording segment failed: ${event.error}")
                        if (!file.delete()) Log.e(TAG, "Unable to delete failed buffer: ${file.name}")
                    } else if (segment.belongsToEvent) {
                        eventSegments += file
                    } else if (continuousRecordingEnabled) {
                        if (!file.delete()) {
                            Log.e(TAG, "Unable to remove buffer before continuous recording: ${file.name}")
                        }
                    } else {
                        preRollSegments.addLast(segment)
                        while (preRollSegments.size > PRE_ROLL_SEGMENT_COUNT) {
                            val expired = preRollSegments.removeFirst().file
                            if (!expired.delete()) {
                                Log.e(TAG, "Unable to delete expired buffer: ${expired.name}")
                            }
                        }
                    }
                    if (shuttingDown) return@start
                    if (finishEventAfterCurrentSegment) {
                        finishEventAfterCurrentSegment = false
                        finishPersonEvent()
                    }
                    if (continuousRecordingEnabled) {
                        if (recording == null) beginRecording(isContinuous = true)
                    } else if (personEventActive &&
                        SystemClock.elapsedRealtime() - lastPersonAt.get() >= POST_ROLL_MS
                    ) {
                        finishPersonEvent()
                        beginPreRollSegment()
                    } else {
                        beginPreRollSegment()
                    }
                }
        } catch (error: SecurityException) {
            currentSegment = null
            lanServer?.clearActiveRecording(file.name)
            activeRecordingFile = null
            Log.e(TAG, "Microphone permission was denied while starting pre-recording", error)
            updateNotification("无法访问麦克风，请重新授予权限")
        } catch (error: IllegalStateException) {
            currentSegment = null
            lanServer?.clearActiveRecording(file.name)
            activeRecordingFile = null
            Log.e(TAG, "Audio/video pre-recording is not supported", error)
            updateNotification("当前设备无法启动预录")
        }
    }

    private fun finishPersonEvent() {
        if (eventSegments.isEmpty()) {
            personEventActive = false
            return
        }
        personEventActive = false
        val parts = eventSegments.toList()
        eventSegments.clear()
        val output = File(recordingsDir, "person_${System.currentTimeMillis()}.mp4")
        val temporary = File(recordingsDir, "${output.nameWithoutExtension}.$MERGE_EXTENSION")
        mergeExecutor.execute {
            try {
                mergeSegments(parts, temporary)
                check(temporary.renameTo(output)) { "Unable to publish merged recording" }
                parts.forEach { file ->
                    if (file.exists() && !file.delete()) {
                        Log.e(TAG, "Unable to delete merged buffer: ${file.name}")
                    }
                }
                mainHandler.post { updateNotification("人物录像已保存") }
            } catch (error: Exception) {
                Log.e(TAG, "Unable to merge pre-recording with person recording", error)
                if (temporary.exists() && !temporary.delete()) {
                    Log.e(TAG, "Unable to delete incomplete recording: ${temporary.name}")
                }
                mainHandler.post { updateNotification("人物录像合并失败，请检查存储空间") }
            }
        }
    }

    private fun mergeSegments(parts: List<File>, output: File) {
        check(parts.isNotEmpty()) { "No recording segments to merge" }
        val formats = mutableMapOf<String, MediaFormat>()
        val durations = mutableListOf<Long>()
        var maxInputSize = 0
        for (file in parts) {
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(file.absolutePath)
                var duration = 0L
                for (track in 0 until extractor.trackCount) {
                    val format = extractor.getTrackFormat(track)
                    val mime = format.getString(MediaFormat.KEY_MIME)
                        ?: error("Recording track has no MIME type")
                    val prior = formats[mime]
                    if (prior == null) {
                        formats[mime] = format
                    } else {
                        check(prior.getString(MediaFormat.KEY_MIME) == mime) {
                            "Recording track formats do not match"
                        }
                    }
                    if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                        maxInputSize = maxOf(maxInputSize, format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE))
                    }
                    if (format.containsKey(MediaFormat.KEY_DURATION)) {
                        duration = maxOf(duration, format.getLong(MediaFormat.KEY_DURATION))
                    }
                    extractor.selectTrack(track)
                }
                var lastSampleTimeUs = 0L
                while (extractor.sampleTrackIndex >= 0) {
                    lastSampleTimeUs = maxOf(lastSampleTimeUs, extractor.sampleTime)
                    extractor.advance()
                }
                durations += maxOf(duration, lastSampleTimeUs + 1)
            } finally {
                extractor.release()
            }
        }
        check(formats.isNotEmpty()) { "Recording segments contain no tracks" }
        val muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var muxerStarted = false
        try {
            formats.entries.firstOrNull { it.key.startsWith("video/") }?.value?.let { videoFormat ->
                if (videoFormat.containsKey(MediaFormat.KEY_ROTATION)) {
                    val rotation = ((videoFormat.getInteger(MediaFormat.KEY_ROTATION) % 360) + 360) % 360
                    muxer.setOrientationHint(rotation)
                }
            }
            val outputTracks = formats.mapValues { (_, format) -> muxer.addTrack(format) }
            muxer.start()
            muxerStarted = true
            var timeOffsetUs = 0L
            val buffer = ByteBuffer.allocateDirect(maxOf(maxInputSize, 4 * 1024 * 1024))
            val bufferInfo = android.media.MediaCodec.BufferInfo()
            parts.forEachIndexed { partIndex, file ->
                val extractor = MediaExtractor()
                try {
                    extractor.setDataSource(file.absolutePath)
                    val sourceTracks = mutableMapOf<Int, Int>()
                    for (track in 0 until extractor.trackCount) {
                        val mime = extractor.getTrackFormat(track).getString(MediaFormat.KEY_MIME)
                            ?: error("Recording track has no MIME type")
                        val outputTrack = outputTracks[mime]
                            ?: error("Recording track format changed during merge")
                        sourceTracks[track] = outputTrack
                        extractor.selectTrack(track)
                    }
                    while (true) {
                        val sourceTrack = extractor.sampleTrackIndex
                        if (sourceTrack < 0) break
                        buffer.clear()
                        val size = extractor.readSampleData(buffer, 0)
                        check(size >= 0 && size <= buffer.capacity()) { "Invalid sample in recording segment" }
                        bufferInfo.set(
                            0,
                            size,
                            timeOffsetUs + extractor.sampleTime,
                            extractor.sampleFlags
                        )
                        muxer.writeSampleData(sourceTracks.getValue(sourceTrack), buffer, bufferInfo)
                        extractor.advance()
                    }
                } finally {
                    extractor.release()
                }
                timeOffsetUs += durations[partIndex]
            }
        } finally {
            try {
                if (muxerStarted) muxer.stop()
            } finally {
                muxer.release()
            }
        }
    }

    private fun purgeExpiredRecordings() {
        val recordings = recordingsDir.listFiles()
        if (recordings == null) {
            Log.e(TAG, "Unable to list recordings for retention cleanup")
            return
        }
        val cutoff = System.currentTimeMillis() - RECORDING_RETENTION_MS
        for (file in recordings) {
            if (file.isFile && file.extension.equals("mp4", ignoreCase = true) &&
                file.name != activeRecordingFile &&
                file.lastModified() < cutoff && !file.delete()
            ) {
                Log.e(TAG, "Unable to delete expired recording: ${file.name}")
            }
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "局域网监控",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun makeNotification(message: String): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("局域网监控")
            .setContentText(message)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setOngoing(true)
            .build()

    private fun updateNotification(message: String) {
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, makeNotification(message))
    }

    private fun ImageProxy.toJpeg(): ByteArray? {
        if (planes.size < 3) return null
        val yPlane = planes[0]
        val uPlane = planes[1]
        val vPlane = planes[2]
        if (width % 2 != 0 || height % 2 != 0) return null
        val nv21 = ByteArray(width * height * 3 / 2)
        val yBuffer = yPlane.buffer
        var output = 0
        for (row in 0 until height) {
            for (column in 0 until width) {
                nv21[output++] = yBuffer.get(row * yPlane.rowStride + column * yPlane.pixelStride)
            }
        }
        val uBuffer = uPlane.buffer
        val vBuffer = vPlane.buffer
        for (row in 0 until height / 2) {
            for (column in 0 until width / 2) {
                nv21[output++] = vBuffer.get(row * vPlane.rowStride + column * vPlane.pixelStride)
                nv21[output++] = uBuffer.get(row * uPlane.rowStride + column * uPlane.pixelStride)
            }
        }
        val rotation = ((imageInfo.rotationDegrees % 360) + 360) % 360
        val (rotatedNv21, rotatedWidth, rotatedHeight) =
            rotateNv21(nv21, width, height, rotation)
        val jpeg = java.io.ByteArrayOutputStream()
        android.graphics.YuvImage(
            rotatedNv21,
            android.graphics.ImageFormat.NV21,
            rotatedWidth,
            rotatedHeight,
            null
        ).compressToJpeg(
            android.graphics.Rect(0, 0, rotatedWidth, rotatedHeight),
            50,
            jpeg
        )
        return jpeg.toByteArray()
    }

    private fun rotateNv21(
        source: ByteArray,
        width: Int,
        height: Int,
        degrees: Int
    ): Triple<ByteArray, Int, Int> {
        if (degrees == 0) return Triple(source, width, height)
        require(degrees == 90 || degrees == 180 || degrees == 270)

        val rotatedWidth = if (degrees == 180) width else height
        val rotatedHeight = if (degrees == 180) height else width
        val result = ByteArray(source.size)
        val chromaWidth = width / 2
        val chromaHeight = height / 2

        fun rotatedIndex(x: Int, y: Int, sourceWidth: Int, sourceHeight: Int): Int =
            when (degrees) {
                90 -> x * sourceHeight + sourceHeight - 1 - y
                180 -> (sourceHeight - 1 - y) * sourceWidth + sourceWidth - 1 - x
                else -> (sourceWidth - 1 - x) * sourceHeight + y
            }

        for (y in 0 until height) {
            for (x in 0 until width) {
                result[rotatedIndex(x, y, width, height)] = source[y * width + x]
            }
        }

        val sourceChromaOffset = width * height
        val resultChromaOffset = rotatedWidth * rotatedHeight
        for (y in 0 until chromaHeight) {
            for (x in 0 until chromaWidth) {
                val sourceIndex = sourceChromaOffset + (y * chromaWidth + x) * 2
                val resultIndex = resultChromaOffset +
                    rotatedIndex(x, y, chromaWidth, chromaHeight) * 2
                result[resultIndex] = source[sourceIndex]
                result[resultIndex + 1] = source[sourceIndex + 1]
            }
        }
        return Triple(result, rotatedWidth, rotatedHeight)
    }

    companion object {
        private const val TAG = "LanWatch"
        private const val CHANNEL_ID = "lan_watch"
        private const val NOTIFICATION_ID = 1001
        private const val PERSON_MODEL = "person_detector.tflite"
        private const val PERSON_SCORE_THRESHOLD = 0.6f
        private const val REQUIRED_PERSON_DETECTIONS = 2
        private const val PERSON_DETECTION_FRAME_INTERVAL = 15
        private const val PREVIEW_FRAME_INTERVAL = 5
        private const val PRE_ROLL_SEGMENT_COUNT = 1
        private const val SEGMENT_DURATION_MS = 3_500L
        private const val POST_ROLL_MS = 8_000L
        private const val BUFFER_EXTENSION = "buffer"
        private const val MERGE_EXTENSION = "merge"
        private const val RECORDING_RETENTION_MS = 7L * 24 * 60 * 60 * 1000
        private const val CLEANUP_INTERVAL_MS = 6L * 60 * 60 * 1000
    }
}
