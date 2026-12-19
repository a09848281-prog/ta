package jp.a09848281.offline3dscan

import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.os.SystemClock
import com.google.ar.core.Anchor
import com.google.ar.core.Camera
import com.google.ar.core.Frame
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.LinkedHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.roundToInt

class ScanRenderer(
    private val displayRotation: () -> Int,
    private val statusCallback: (String, Int, Int, CoverageSnapshot) -> Unit
) : GLSurfaceView.Renderer {
    @Volatile private var session: Session? = null
    @Volatile private var store: ScanDataStore? = null
    @Volatile private var scanActive = false
    @Volatile private var arPaused = true
    @Volatile private var quality = Quality.STANDARD

    private val pointsLock = Any()
    private val points = LinkedHashMap<Voxel, ScanPoint>()
    private val coverageTracker = CoverageTracker()
    @Volatile private var scanAnchor: Anchor? = null
    private val statusPending = AtomicBoolean(false)
    private var lastStatusAt = 0L
    private var lastCaptureAt = 0L
    private var viewWidth = 1
    private var viewHeight = 1
    private var cameraTextureId = 0
    private var cameraProgram = 0
    private var pointProgram = 0
    private var pointBuffer: FloatBuffer? = null
    private var pointBufferCapacity = 0
    private var pointCount = 0
    private val viewMatrix = FloatArray(16)
    private val projectionMatrix = FloatArray(16)
    private val viewProjectionMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
    private val anchorModelMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
    private val pointMvpMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
    @Volatile private var pointVersion = 0
    private var uploadedPointVersion = -1
    private val textureVertices = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
    private val textureCoordinates = floatArrayOf(0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f)
    private val textureVertexBuffer = directBuffer(textureVertices)
    private val textureCoordinateBuffer = directBuffer(textureCoordinates)
    private val transformedTextureBuffer = directBuffer(FloatArray(8))

    fun attachSession(value: Session?) {
        session = value
        value?.let {
            if (cameraTextureId != 0) it.setCameraTextureName(cameraTextureId)
        }
        arPaused = value == null
    }

    fun setStore(value: ScanDataStore?) {
        store = value
    }

    fun setScanActive(value: Boolean) {
        scanActive = value
        lastCaptureAt = 0L
    }

    fun setArPaused(value: Boolean) {
        arPaused = value
    }

    fun setQuality(value: Quality) {
        quality = value
    }

    fun snapshotPoints(): List<ScanPoint> = synchronized(pointsLock) { points.values.toList() }

    fun coverageSnapshot(): CoverageSnapshot = coverageTracker.snapshot()

    fun clearPoints() {
        synchronized(pointsLock) { points.clear() }
        scanAnchor?.detach()
        scanAnchor = null
        coverageTracker.reset()
        pointVersion++
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES20.glClearColor(1f, 1f, 1f, 1f)
        cameraTextureId = createExternalTexture()
        cameraProgram = createProgram(CAMERA_VERTEX_SHADER, CAMERA_FRAGMENT_SHADER)
        pointProgram = createProgram(POINT_VERTEX_SHADER, POINT_FRAGMENT_SHADER)
        session?.setCameraTextureName(cameraTextureId)
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewWidth = width.coerceAtLeast(1)
        viewHeight = height.coerceAtLeast(1)
        GLES20.glViewport(0, 0, viewWidth, viewHeight)
    }

    override fun onDrawFrame(gl: GL10?) {
        val activeSession = session
        if (activeSession != null && !arPaused) {
            try {
                activeSession.setDisplayGeometry(displayRotation(), viewWidth, viewHeight)
                val frame = activeSession.update()
                drawCamera(frame)
                GLES20.glClear(GLES20.GL_DEPTH_BUFFER_BIT)
                val camera = frame.camera
                if (camera.trackingState == TrackingState.TRACKING) {
                    updateMatrices(camera)
                    if (scanActive) {
                        try {
                            if (scanAnchor == null) scanAnchor = activeSession.createAnchor(camera.pose)
                            coverageTracker.observe(camera.pose)
                            scanAnchor?.let { anchor ->
                                collectPointCloud(frame, anchor)
                                maybeCaptureSourceFrame(frame, anchor)
                            }
                        } catch (_: Exception) {
                            publishStatus("スキャン基準点を初期化中", snapshotCount(), store?.frameCount ?: 0)
                        }
                    }
                    drawPoints()
                    publishStatus("追跡中", snapshotCount(), store?.frameCount ?: 0)
                } else {
                    drawPoints()
                    publishStatus("位置推定中", snapshotCount(), store?.frameCount ?: 0)
                }
                return
            } catch (e: Exception) {
                publishStatus("追跡エラー: ${e.javaClass.simpleName}", snapshotCount(), store?.frameCount ?: 0)
            }
        }

        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)
        drawPoints()
        val label = if (scanActive) "カメラ待機中" else "スキャン停止中"
        publishStatus(label, snapshotCount(), store?.frameCount ?: 0)
    }

    private fun drawCamera(frame: Frame) {
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        GLES20.glUseProgram(cameraProgram)
        frame.transformDisplayUvCoords(textureCoordinateBuffer, transformedTextureBuffer)
        transformedTextureBuffer.position(0)

        val positionHandle = GLES20.glGetAttribLocation(cameraProgram, "aPosition")
        val uvHandle = GLES20.glGetAttribLocation(cameraProgram, "aTexCoord")
        val samplerHandle = GLES20.glGetUniformLocation(cameraProgram, "uTexture")
        GLES20.glEnableVertexAttribArray(positionHandle)
        GLES20.glVertexAttribPointer(positionHandle, 2, GLES20.GL_FLOAT, false, 0, textureVertexBuffer)
        GLES20.glEnableVertexAttribArray(uvHandle)
        GLES20.glVertexAttribPointer(uvHandle, 2, GLES20.GL_FLOAT, false, 0, transformedTextureBuffer)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTextureId)
        GLES20.glUniform1i(samplerHandle, 0)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(positionHandle)
        GLES20.glDisableVertexAttribArray(uvHandle)
        GLES20.glEnable(GLES20.GL_DEPTH_TEST)
    }

    private fun updateMatrices(camera: Camera) {
        camera.getViewMatrix(viewMatrix, 0)
        camera.getProjectionMatrix(projectionMatrix, 0, 0.05f, 50f)
        Matrix.multiplyMM(viewProjectionMatrix, 0, projectionMatrix, 0, viewMatrix, 0)
    }

    private fun collectPointCloud(frame: Frame, anchor: Anchor) {
        try {
            frame.acquirePointCloud().use { cloud ->
                val data = cloud.points
                synchronized(pointsLock) {
                    val limit = quality.maxPoints
                    var changed = false
                    while (data.remaining() >= 4) {
                        val x = data.get()
                        val y = data.get()
                        val z = data.get()
                        val confidence = data.get()
                        if (confidence < MIN_CONFIDENCE || !x.isFinite() || !y.isFinite() || !z.isFinite()) continue
                        // Transform this frame's world points into the persistent scan-anchor space.
                        val local = anchor.pose.inverse().transformPoint(floatArrayOf(x, y, z))
                        if (local.any { !it.isFinite() }) continue
                        val step = quality.voxelSize
                        val key = Voxel(
                            (local[0] / step).roundToInt(),
                            (local[1] / step).roundToInt(),
                            (local[2] / step).roundToInt()
                        )
                        if (!points.containsKey(key)) {
                            // Keep the moving scan window useful after the initial point cap is reached.
                            // Old voxels are evicted FIFO instead of silently freezing the cloud at its first view.
                            if (points.size >= limit) {
                                val oldest = points.entries.firstOrNull()?.key
                                if (oldest != null) points.remove(oldest)
                            }
                            if (points.size < limit) {
                                points[key] = ScanPoint(local[0], local[1], local[2], confidence)
                                changed = true
                            }
                        }
                    }
                    if (changed) pointVersion++
                }
            }
        } catch (_: Exception) {
            // A point-cloud frame may be unavailable; retain the last valid points.
        }
    }

    private fun maybeCaptureSourceFrame(frame: Frame, anchor: Anchor) {
        val currentStore = store ?: return
        val now = SystemClock.elapsedRealtime()
        if (now - lastCaptureAt < quality.captureIntervalMs) return
        var image: android.media.Image? = null
        try {
            image = frame.acquireCameraImage()
            val intrinsics = frame.camera.imageIntrinsics
            val sourceDimensions = IntArray(2)
            val focal = FloatArray(2)
            val principal = FloatArray(2)
            intrinsics.getImageDimensions(sourceDimensions, 0)
            intrinsics.getFocalLength(focal, 0)
            intrinsics.getPrincipalPoint(principal, 0)
            if (sourceDimensions[0] <= 0 || sourceDimensions[1] <= 0) {
                throw IllegalStateException("ARCore camera image dimensions are invalid")
            }
            val sx = image.width.toFloat() / sourceDimensions[0]
            val sy = image.height.toFloat() / sourceDimensions[1]
            val calibration = CameraCalibration(
                image.width,
                image.height,
                focal[0] * sx,
                focal[1] * sy,
                principal[0] * sx,
                principal[1] * sy
            )
            val anchorRelativeCameraPose = anchor.pose.inverse().compose(frame.camera.pose)
            currentStore.capture(image, anchorRelativeCameraPose, calibration)
            image = null // capture() owns and closes the Image from this point.
            lastCaptureAt = now
        } catch (_: Exception) {
            // ARCore can temporarily have no CPU camera image or calibration.
            try { image?.close() } catch (_: Exception) { }
        }
    }

    private fun drawPoints() {
        if (pointProgram == 0) return
        if (uploadedPointVersion != pointVersion) {
            val local = snapshotPoints()
            if (local.isEmpty()) {
                pointCount = 0
                uploadedPointVersion = pointVersion
                return
            }
            val raw = FloatArray(local.size * 3)
            var index = 0
            local.forEach {
                raw[index++] = it.x
                raw[index++] = it.y
                raw[index++] = it.z
            }
            ensurePointBuffer(raw.size)
            val updatedBuffer = pointBuffer ?: return
            updatedBuffer.clear()
            updatedBuffer.put(raw)
            updatedBuffer.position(0)
            pointCount = local.size
            uploadedPointVersion = pointVersion
        }
        if (pointCount <= 0) return
        val buffer = pointBuffer ?: return
        buffer.position(0)

        GLES20.glUseProgram(pointProgram)
        val positionHandle = GLES20.glGetAttribLocation(pointProgram, "aPosition")
        val matrixHandle = GLES20.glGetUniformLocation(pointProgram, "uMvp")
        val colorHandle = GLES20.glGetUniformLocation(pointProgram, "uColor")
        GLES20.glEnableVertexAttribArray(positionHandle)
        GLES20.glVertexAttribPointer(positionHandle, 3, GLES20.GL_FLOAT, false, 0, buffer)
        val anchor = scanAnchor
        if (anchor != null) {
            anchor.pose.toMatrix(anchorModelMatrix, 0)
            Matrix.multiplyMM(pointMvpMatrix, 0, viewProjectionMatrix, 0, anchorModelMatrix, 0)
        } else {
            Matrix.setIdentityM(anchorModelMatrix, 0)
            System.arraycopy(viewProjectionMatrix, 0, pointMvpMatrix, 0, 16)
        }
        GLES20.glUniformMatrix4fv(matrixHandle, 1, false, pointMvpMatrix, 0)
        GLES20.glUniform4f(colorHandle, 0.10f, 0.72f, 0.34f, 1f)
        GLES20.glDrawArrays(GLES20.GL_POINTS, 0, pointCount)
        GLES20.glDisableVertexAttribArray(positionHandle)
    }

    private fun ensurePointBuffer(requiredFloats: Int) {
        if (requiredFloats <= pointBufferCapacity) return
        pointBufferCapacity = requiredFloats
        pointBuffer = ByteBuffer.allocateDirect(requiredFloats * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer()
    }

    private fun snapshotCount(): Int = synchronized(pointsLock) { points.size }

    private fun publishStatus(text: String, count: Int, frames: Int) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastStatusAt < 350L || !statusPending.compareAndSet(false, true)) return
        lastStatusAt = now
        statusCallback(text, count, frames, coverageTracker.snapshot())
        statusPending.set(false)
    }

    private fun createExternalTexture(): Int {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, ids[0])
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        return ids[0]
    }

    private fun createProgram(vertexSource: String, fragmentSource: String): Int {
        val vertex = compileShader(GLES20.GL_VERTEX_SHADER, vertexSource)
        val fragment = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSource)
        return GLES20.glCreateProgram().also { program ->
            GLES20.glAttachShader(program, vertex)
            GLES20.glAttachShader(program, fragment)
            GLES20.glLinkProgram(program)
            val status = IntArray(1)
            GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0)
            if (status[0] == 0) {
                val message = GLES20.glGetProgramInfoLog(program)
                GLES20.glDeleteProgram(program)
                throw IllegalStateException("OpenGL program link failed: $message")
            }
        }
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val message = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            throw IllegalStateException("OpenGL shader compile failed: $message")
        }
        return shader
    }

    private data class Voxel(val x: Int, val y: Int, val z: Int)

    enum class Quality(val maxPoints: Int, val voxelSize: Float, val captureIntervalMs: Long) {
        LOW(8_000, 0.025f, 1_800L),
        STANDARD(20_000, 0.015f, 1_100L),
        HIGH(35_000, 0.010f, 800L),
        MAXIMUM(45_000, 0.008f, 650L)
    }

    companion object {
        private const val MIN_CONFIDENCE = 0.18f

        private fun directBuffer(values: FloatArray): FloatBuffer {
            val buffer = ByteBuffer.allocateDirect(values.size * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer()
            buffer.put(values)
            buffer.position(0)
            return buffer
        }

        private const val CAMERA_VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec2 aTexCoord;
            varying vec2 vTexCoord;
            void main() { gl_Position = aPosition; vTexCoord = aTexCoord; }
        """

        private const val CAMERA_FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES uTexture;
            varying vec2 vTexCoord;
            void main() { gl_FragColor = texture2D(uTexture, vTexCoord); }
        """

        private const val POINT_VERTEX_SHADER = """
            uniform mat4 uMvp;
            attribute vec4 aPosition;
            void main() { gl_Position = uMvp * aPosition; gl_PointSize = 5.0; }
        """

        private const val POINT_FRAGMENT_SHADER = """
            precision mediump float;
            uniform vec4 uColor;
            void main() { gl_FragColor = uColor; }
        """
    }
}
