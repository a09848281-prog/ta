package jp.a09848281.offline3dscan

import android.app.Activity
import android.graphics.Color
import android.graphics.BitmapFactory
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import android.opengl.Matrix
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import java.util.LinkedHashMap

/** Interactive viewer for the reconstructed, photo-coloured triangle surface. */
class MeshPreviewActivity : Activity() {
    private var surfaceView: GLSurfaceView? = null
    private var meshRenderer: SurfaceRenderer? = null
    private var lastX = 0f
    private var lastY = 0f
    private var lastPinch = 0f
    private lateinit var message: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.WHITE
        window.navigationBarColor = Color.WHITE
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility =
            View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
        }
        message = TextView(this).apply {
            text = "3Dモデルを読み込んでいます…"
            textSize = 13f
            setTextColor(Color.DKGRAY)
            setPadding(dp(14), dp(10), dp(14), dp(8))
        }
        root.addView(message)
        val close = Button(this).apply {
            text = "閉じる"
            isAllCaps = false
            setOnClickListener { finish() }
        }
        root.addView(close, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        setContentView(root)

        val path = intent.getStringExtra(EXTRA_PREVIEW_PATH)
        if (path.isNullOrBlank()) {
            Toast.makeText(this, "3Dモデルのパスがありません", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        Thread({
            try {
                val model = readPreview(File(path))
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    message.text = "赤い斜線: 撮影情報が不足している面　|　ドラッグ: 回転　|　ピンチ: 拡大縮小"
                    val newRenderer = SurfaceRenderer(model, File(path).parentFile ?: filesDir)
                    meshRenderer = newRenderer
                    val view = GLSurfaceView(this).apply {
                        setEGLContextClientVersion(2)
                        preserveEGLContextOnPause = true
                        setRenderer(newRenderer)
                        // A static model needs no permanent render loop; redraw only after camera gestures.
                        renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
                        setOnTouchListener { _, event -> handleTouch(event); true }
                    }
                    surfaceView = view
                    root.addView(view, 1, LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
                    ))
                    view.requestRender()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    message.text = "モデルを表示できません: ${e.localizedMessage ?: e.javaClass.simpleName}"
                    Toast.makeText(this, message.text, Toast.LENGTH_LONG).show()
                }
            }
        }, "mesh-preview-loader").start()
    }

    private fun readPreview(file: File): PreviewMesh {
        require(file.isFile && file.length() >= 8L) { "プレビューファイルが見つかりません" }
        DataInputStream(BufferedInputStream(FileInputStream(file), 256 * 1024)).use { input ->
            val magic = readIntLe(input)
            require(magic == PREVIEW_MAGIC) { "メッシュ形式が一致しません" }
            val triangles = readIntLe(input)
            require(triangles in 1..MAX_PREVIEW_TRIANGLES) { "面数が不正です: $triangles" }
            val floats = triangles.toLong() * 3L * FLOATS_PER_VERTEX
            val bytes = 8L + triangles.toLong() * (4L + 3L * FLOATS_PER_VERTEX * 4L)
            require(bytes <= Int.MAX_VALUE && file.length() == bytes) { "メッシュデータのサイズが一致しません" }
            val storage = ByteBuffer.allocateDirect((floats * 4L).toInt()).order(ByteOrder.nativeOrder())
            val out = storage.asFloatBuffer()
            val batches = ArrayList<TextureBatch>()
            var currentTexture = Int.MIN_VALUE
            var batchFirstVertex = 0
            var minX = Float.POSITIVE_INFINITY
            var minY = Float.POSITIVE_INFINITY
            var minZ = Float.POSITIVE_INFINITY
            var maxX = Float.NEGATIVE_INFINITY
            var maxY = Float.NEGATIVE_INFINITY
            var maxZ = Float.NEGATIVE_INFINITY
            repeat(triangles) {
                val textureId = readIntLe(input)
                if (textureId != currentTexture) {
                    if (currentTexture != Int.MIN_VALUE) {
                        batches += TextureBatch(currentTexture, batchFirstVertex, out.position() / FLOATS_PER_VERTEX - batchFirstVertex)
                    }
                    currentTexture = textureId
                    batchFirstVertex = out.position() / FLOATS_PER_VERTEX
                }
                repeat(3) {
                    val x = readFloatLe(input)
                    val y = readFloatLe(input)
                    val z = readFloatLe(input)
                    val r = readFloatLe(input).coerceIn(0f, 1f)
                    val g = readFloatLe(input).coerceIn(0f, 1f)
                    val b = readFloatLe(input).coerceIn(0f, 1f)
                    val coverage = readFloatLe(input).coerceIn(0f, 1f)
                    val u = readFloatLe(input).coerceIn(0f, 1f)
                    val v = readFloatLe(input).coerceIn(0f, 1f)
                    require(x.isFinite() && y.isFinite() && z.isFinite() && u.isFinite() && v.isFinite()) {
                        "座標またはUVに不正な値があります"
                    }
                    out.put(x).put(y).put(z).put(r).put(g).put(b).put(coverage).put(u).put(v)
                    minX = min(minX, x); minY = min(minY, y); minZ = min(minZ, z)
                    maxX = max(maxX, x); maxY = max(maxY, y); maxZ = max(maxZ, z)
                }
            }
            if (currentTexture != Int.MIN_VALUE) {
                batches += TextureBatch(currentTexture, batchFirstVertex, out.position() / FLOATS_PER_VERTEX - batchFirstVertex)
            }
            out.position(0)
            val cx = (minX + maxX) * 0.5f
            val cy = (minY + maxY) * 0.5f
            val cz = (minZ + maxZ) * 0.5f
            val radius = max(0.01f, 0.5f * sqrt(
                (maxX - minX) * (maxX - minX) +
                    (maxY - minY) * (maxY - minY) +
                    (maxZ - minZ) * (maxZ - minZ)
            ))
            return PreviewMesh(out, triangles * 3, batches, cx, cy, cz, radius)
        }
    }

    private fun handleTouch(event: MotionEvent) {
        val renderer = surfaceView?.let { (it as? GLSurfaceView) } ?: return
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastX = event.x
                lastY = event.y
                lastPinch = 0f
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (event.pointerCount >= 2) lastPinch = pointerDistance(event)
            }
            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount >= 2) {
                    val current = pointerDistance(event)
                    if (lastPinch > 0f && current > 0f) {
                        val scale = lastPinch / current
                        currentRenderer()?.zoomBy(scale)
                    }
                    lastPinch = current
                } else {
                    val dx = event.x - lastX
                    val dy = event.y - lastY
                    currentRenderer()?.orbitBy(dx * 0.45f, dy * 0.45f)
                }
                lastX = event.x
                lastY = event.y
                renderer.requestRender()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_UP -> lastPinch = 0f
        }
    }

    private fun currentRenderer(): SurfaceRenderer? = meshRenderer

    private fun pointerDistance(event: MotionEvent): Float {
        if (event.pointerCount < 2) return 0f
        val dx = event.getX(0) - event.getX(1)
        val dy = event.getY(0) - event.getY(1)
        return sqrt(dx * dx + dy * dy)
    }

    override fun onResume() {
        super.onResume()
        surfaceView?.onResume()
    }

    override fun onPause() {
        surfaceView?.onPause()
        super.onPause()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private data class TextureBatch(val textureFrameId: Int, val firstVertex: Int, val vertexCount: Int)

    private data class PreviewMesh(
        val vertices: FloatBuffer,
        val vertexCount: Int,
        val batches: List<TextureBatch>,
        val centerX: Float,
        val centerY: Float,
        val centerZ: Float,
        val radius: Float
    )

    private class SurfaceRenderer(
        private val mesh: PreviewMesh,
        private val projectDir: File
    ) : GLSurfaceView.Renderer {
        @Volatile private var yaw = -32f
        @Volatile private var pitch = 18f
        @Volatile private var zoom = 2.8f
        private var program = 0
        private var positionHandle = 0
        private var colourHandle = 0
        private var coverageHandle = 0
        private var uvHandle = 0
        private var mvpHandle = 0
        private var samplerHandle = 0
        private var texturedHandle = 0
        private val photoTextures = LinkedHashMap<Int, Int>()
        private val view = FloatArray(16)
        private val projection = FloatArray(16)
        private val mvp = FloatArray(16)
        private var width = 1
        private var height = 1

        fun orbitBy(dx: Float, dy: Float) {
            yaw = (yaw + dx) % 360f
            pitch = (pitch + dy).coerceIn(-85f, 85f)
        }

        fun zoomBy(factor: Float) {
            if (factor.isFinite() && factor > 0f) zoom = (zoom * factor).coerceIn(1.25f, 12f)
        }

        override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
            GLES20.glClearColor(1f, 1f, 1f, 1f)
            GLES20.glEnable(GLES20.GL_DEPTH_TEST)
            GLES20.glDisable(GLES20.GL_CULL_FACE)
            program = createProgram(VERTEX_SHADER, FRAGMENT_SHADER)
            positionHandle = GLES20.glGetAttribLocation(program, "aPosition")
            colourHandle = GLES20.glGetAttribLocation(program, "aColour")
            coverageHandle = GLES20.glGetAttribLocation(program, "aCoverage")
            uvHandle = GLES20.glGetAttribLocation(program, "aUv")
            mvpHandle = GLES20.glGetUniformLocation(program, "uMvp")
            samplerHandle = GLES20.glGetUniformLocation(program, "uPhoto")
            texturedHandle = GLES20.glGetUniformLocation(program, "uTextured")
            loadPhotoTextures()
        }

        override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
            this.width = width.coerceAtLeast(1)
            this.height = height.coerceAtLeast(1)
            GLES20.glViewport(0, 0, this.width, this.height)
        }

        override fun onDrawFrame(gl: GL10?) {
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)
            if (program == 0) return
            val eyeX = mesh.centerX + (kotlin.math.cos(Math.toRadians(yaw.toDouble())) * kotlin.math.cos(Math.toRadians(pitch.toDouble())) * mesh.radius * zoom).toFloat()
            val eyeY = mesh.centerY + (kotlin.math.sin(Math.toRadians(yaw.toDouble())) * kotlin.math.cos(Math.toRadians(pitch.toDouble())) * mesh.radius * zoom).toFloat()
            val eyeZ = mesh.centerZ + (kotlin.math.sin(Math.toRadians(pitch.toDouble())) * mesh.radius * zoom).toFloat()
            Matrix.setLookAtM(view, 0, eyeX, eyeY, eyeZ, mesh.centerX, mesh.centerY, mesh.centerZ, 0f, 0f, 1f)
            val aspect = width.toFloat() / height.toFloat()
            val near = max(0.001f, mesh.radius * 0.005f)
            val far = mesh.radius * 20f + zoom * mesh.radius
            val top = near * kotlin.math.tan(Math.toRadians(22.5)).toFloat()
            val right = top * aspect
            Matrix.frustumM(projection, 0, -right, right, -top, top, near, far)
            Matrix.multiplyMM(mvp, 0, projection, 0, view, 0)

            GLES20.glUseProgram(program)
            GLES20.glUniformMatrix4fv(mvpHandle, 1, false, mvp, 0)
            GLES20.glUniform1i(samplerHandle, 0)
            val strideBytes = FLOATS_PER_VERTEX * 4
            val data = mesh.vertices.duplicate()
            data.position(0)
            GLES20.glEnableVertexAttribArray(positionHandle)
            GLES20.glVertexAttribPointer(positionHandle, 3, GLES20.GL_FLOAT, false, strideBytes, data)
            data.position(3)
            GLES20.glEnableVertexAttribArray(colourHandle)
            GLES20.glVertexAttribPointer(colourHandle, 3, GLES20.GL_FLOAT, false, strideBytes, data)
            data.position(6)
            GLES20.glEnableVertexAttribArray(coverageHandle)
            GLES20.glVertexAttribPointer(coverageHandle, 1, GLES20.GL_FLOAT, false, strideBytes, data)
            data.position(7)
            GLES20.glEnableVertexAttribArray(uvHandle)
            GLES20.glVertexAttribPointer(uvHandle, 2, GLES20.GL_FLOAT, false, strideBytes, data)

            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            for (batch in mesh.batches) {
                val texture = photoTextures[batch.textureFrameId] ?: 0
                GLES20.glUniform1i(texturedHandle, if (texture != 0) 1 else 0)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture)
                GLES20.glDrawArrays(GLES20.GL_TRIANGLES, batch.firstVertex, batch.vertexCount)
            }
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
            GLES20.glDisableVertexAttribArray(positionHandle)
            GLES20.glDisableVertexAttribArray(colourHandle)
            GLES20.glDisableVertexAttribArray(coverageHandle)
            GLES20.glDisableVertexAttribArray(uvHandle)
        }

        /** Upload a memory-bounded copy of each key-frame photo; the originals remain untouched on disk. */
        private fun loadPhotoTextures() {
            photoTextures.values.forEach { id -> GLES20.glDeleteTextures(1, intArrayOf(id), 0) }
            photoTextures.clear()
            val ids = mesh.batches.map { it.textureFrameId }.distinct().take(MAX_PHOTO_TEXTURES)
            val maxSize = IntArray(1)
            GLES20.glGetIntegerv(GLES20.GL_MAX_TEXTURE_SIZE, maxSize, 0)
            val maxSide = min(MAX_TEXTURE_SIDE, maxSize[0].coerceAtLeast(256))
            for (frameId in ids) {
                val file = File(projectDir, "frames/frame_%04d.jpg".format(java.util.Locale.US, frameId))
                if (!file.isFile) continue
                try {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(file.absolutePath, bounds)
                    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) continue
                    var sample = 1
                    while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxSide) sample *= 2
                    val bitmap = BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply {
                        inSampleSize = sample
                        inPreferredConfig = android.graphics.Bitmap.Config.ARGB_8888
                    }) ?: continue
                    val textureId = IntArray(1)
                    GLES20.glGenTextures(1, textureId, 0)
                    if (textureId[0] == 0) {
                        bitmap.recycle()
                        continue
                    }
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId[0])
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
                    GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
                    bitmap.recycle()
                    photoTextures[frameId] = textureId[0]
                } catch (_: Exception) {
                    // A missing or unsupported source image falls back to the stored vertex colours.
                }
            }
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        }

        private fun createProgram(vertex: String, fragment: String): Int {
            val vs = compile(GLES20.GL_VERTEX_SHADER, vertex)
            val fs = compile(GLES20.GL_FRAGMENT_SHADER, fragment)
            val id = GLES20.glCreateProgram()
            GLES20.glAttachShader(id, vs)
            GLES20.glAttachShader(id, fs)
            GLES20.glLinkProgram(id)
            val status = IntArray(1)
            GLES20.glGetProgramiv(id, GLES20.GL_LINK_STATUS, status, 0)
            GLES20.glDeleteShader(vs)
            GLES20.glDeleteShader(fs)
            check(status[0] != 0) { "シェーダーのリンクに失敗しました: ${GLES20.glGetProgramInfoLog(id)}" }
            return id
        }

        private fun compile(type: Int, source: String): Int {
            val shader = GLES20.glCreateShader(type)
            GLES20.glShaderSource(shader, source)
            GLES20.glCompileShader(shader)
            val status = IntArray(1)
            GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
            if (status[0] == 0) {
                val log = GLES20.glGetShaderInfoLog(shader)
                GLES20.glDeleteShader(shader)
                throw IllegalStateException(log)
            }
            return shader
        }

        companion object {
            private const val VERTEX_SHADER = """
                attribute vec3 aPosition;
                attribute vec3 aColour;
                attribute float aCoverage;
                attribute vec2 aUv;
                uniform mat4 uMvp;
                varying vec3 vPosition;
                varying vec3 vColour;
                varying float vCoverage;
                varying vec2 vUv;
                void main() {
                    vPosition = aPosition;
                    vColour = aColour;
                    vCoverage = aCoverage;
                    vUv = vec2(aUv.x, 1.0 - aUv.y);
                    gl_Position = uMvp * vec4(aPosition, 1.0);
                }
            """
            private const val FRAGMENT_SHADER = """
                precision mediump float;
                uniform sampler2D uPhoto;
                uniform int uTextured;
                varying vec3 vPosition;
                varying vec3 vColour;
                varying float vCoverage;
                varying vec2 vUv;
                void main() {
                    if (vCoverage < 0.5) {
                        float band = fract((vPosition.x + vPosition.y * 0.73 + vPosition.z * 0.37) * 85.0);
                        float hatch = step(0.58, band);
                        vec3 redDark = vec3(0.62, 0.035, 0.035);
                        vec3 redBright = vec3(1.0, 0.13, 0.13);
                        gl_FragColor = vec4(mix(redDark, redBright, hatch), 1.0);
                    } else if (uTextured == 1) {
                        gl_FragColor = vec4(texture2D(uPhoto, vUv).rgb, 1.0);
                    } else {
                        gl_FragColor = vec4(vColour, 1.0);
                    }
                }
            """
        }
    }

    companion object {
        const val EXTRA_PREVIEW_PATH = "jp.a09848281.offline3dscan.PREVIEW_PATH"
        private const val PREVIEW_MAGIC = 0x314D334F
        private const val FLOATS_PER_VERTEX = 9
        private const val MAX_PREVIEW_TRIANGLES = 260_000
        private const val MAX_PHOTO_TEXTURES = 10
        private const val MAX_TEXTURE_SIDE = 1024

        private fun readIntLe(input: DataInputStream): Int =
            (input.readUnsignedByte()) or
                (input.readUnsignedByte() shl 8) or
                (input.readUnsignedByte() shl 16) or
                (input.readUnsignedByte() shl 24)

        private fun readFloatLe(input: DataInputStream): Float = Float.fromBits(readIntLe(input))
    }
}
