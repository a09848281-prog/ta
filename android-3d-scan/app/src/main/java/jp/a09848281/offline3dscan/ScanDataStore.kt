package jp.a09848281.offline3dscan

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.media.Image
import com.google.ar.core.Pose
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Camera intrinsics for the exact YUV image being saved. Coordinates use the image's own pixel space. */
data class CameraCalibration(
    val width: Int,
    val height: Int,
    val fx: Float,
    val fy: Float,
    val cx: Float,
    val cy: Float
) {
    fun isValid(): Boolean =
        width > 0 && height > 0 && fx.isFinite() && fy.isFinite() &&
            cx.isFinite() && cy.isFinite() && fx > 0f && fy > 0f
}

/** App-private scan project store. The queue is bounded and no network I/O is performed. */
class ScanDataStore(context: Context) {
    val rootDir = File(context.filesDir, "scan_work/${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(8)}")
    private val framesDir = File(rootDir, "frames")
    private val io: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "offline-scan-file-writer").apply { priority = Thread.NORM_PRIORITY - 1 }
    }
    private val nextFrameNumber = AtomicInteger(0)
    private val savedFrameCount = AtomicInteger(0)
    private val pendingCount = AtomicInteger(0)
    private val error = AtomicReference<String?>(null)
    @Volatile private var closed = false

    init {
        check(framesDir.mkdirs() || framesDir.isDirectory) {
            "スキャン用フォルダを作成できませんでした"
        }
    }

    /** Number of source images that were successfully written, not merely queued. */
    val frameCount: Int get() = savedFrameCount.get()
    val pendingFrames: Int get() = pendingCount.get()
    val lastError: String? get() = error.get()

    /**
     * Takes ownership of [frameImage]. It is closed on every path, including queue rejection and write failure.
     * The image and its exact camera intrinsics are committed as a pair using temporary files and rename.
     */
    fun capture(frameImage: Image, pose: Pose, calibration: CameraCalibration) {
        if (closed) {
            frameImage.close()
            return
        }
        // Reserve a queue slot before consuming a source-frame number. Rejected frames must not
        // exhaust the 120-photo budget when slow storage temporarily fills the writer queue.
        if (pendingCount.incrementAndGet() > MAX_PENDING_WRITES) {
            pendingCount.decrementAndGet()
            frameImage.close()
            return
        }
        val number = nextFrameNumber.incrementAndGet()
        if (number > MAX_SOURCE_FRAMES) {
            pendingCount.decrementAndGet()
            frameImage.close()
            return
        }

        try {
            io.execute {
                val imageName = imageName(number)
                val imageFile = File(framesDir, imageName)
                val imageTemp = File(framesDir, "$imageName.tmp")
                val sidecar = File(framesDir, sidecarName(number))
                val sidecarTemp = File(framesDir, "${sidecar.name}.tmp")
                try {
                    require(calibration.isValid()) { "カメラ内部パラメータが不正です" }
                    val jpeg = imageToJpeg(frameImage, JPEG_QUALITY)
                    FileOutputStream(imageTemp).use { stream ->
                        stream.write(jpeg)
                        stream.fd.sync()
                    }
                    val translation = pose.translation
                    val rotation = pose.rotationQuaternion
                    val intrinsics = JSONObject()
                        .put("fx", calibration.fx)
                        .put("fy", calibration.fy)
                        .put("cx", calibration.cx)
                        .put("cy", calibration.cy)
                        .put("width", calibration.width)
                        .put("height", calibration.height)
                    val metadata = JSONObject()
                        .put("frame", number)
                        .put("timestampNs", System.nanoTime())
                        .put("translation", JSONArray(listOf(translation[0], translation[1], translation[2])))
                        .put("rotationQuaternion", JSONArray(listOf(rotation[0], rotation[1], rotation[2], rotation[3])))
                        .put("width", calibration.width)
                        .put("height", calibration.height)
                        .put("intrinsics", intrinsics)
                    FileOutputStream(sidecarTemp).use { stream ->
                        stream.write(metadata.toString().toByteArray(Charsets.UTF_8))
                        stream.fd.sync()
                    }
                    check(imageTemp.renameTo(imageFile)) { "写真ファイルを確定できませんでした" }
                    if (!sidecarTemp.renameTo(sidecar)) {
                        imageFile.delete()
                        throw IllegalStateException("写真情報ファイルを確定できませんでした")
                    }
                    savedFrameCount.incrementAndGet()
                } catch (e: Exception) {
                    imageTemp.delete()
                    sidecarTemp.delete()
                    imageFile.delete()
                    sidecar.delete()
                    error.set(e.localizedMessage ?: e.javaClass.simpleName)
                } finally {
                    try { frameImage.close() } catch (_: Exception) { }
                    pendingCount.decrementAndGet()
                }
            }
        } catch (e: Exception) {
            pendingCount.decrementAndGet()
            try { frameImage.close() } catch (_: Exception) { }
            error.set(e.localizedMessage ?: e.javaClass.simpleName)
        }
    }

    /** Waits until all previously queued image writes have finished. Call from a worker thread. */
    fun awaitIdle(timeoutSeconds: Long = 45) {
        if (closed) {
            check(pendingCount.get() == 0) { "保存キューが終了していません" }
            return
        }
        io.submit { }.get(timeoutSeconds, TimeUnit.SECONDS)
    }

    /** Writes the sparse tracking cloud and project metadata; camera images remain available for reconstruction. */
    fun saveProject(points: List<ScanPoint>, quality: String, coverage: CoverageSnapshot? = null): File {
        awaitIdle()
        val model = File(rootDir, "pointcloud.ply")
        val modelTemp = File(rootDir, "pointcloud.ply.tmp")
        FileOutputStream(modelTemp).use { PLYWriter.write(points, it); it.fd.sync() }
        if (model.exists()) check(model.delete()) { "古い点群ファイルを置き換えられません" }
        check(modelTemp.renameTo(model)) { "点群ファイルを確定できませんでした" }

        val safeQuality = quality.filter { it.isLetterOrDigit() || it == '_' || it == '-' }.take(32)
        val manifest = JSONObject()
            .put("formatVersion", 2)
            .put("quality", safeQuality)
            .put("vertexCount", points.size)
            .put("sourceFrameCount", frameCount)
            .put("geometry", "sparse_arcore_feature_point_cloud")
            .put("hasSparsePointCloud", true)
            .put("hasSurfaceMesh", File(rootDir, "surface_mesh.ply").isFile)
            .put("hasPhotoColour", false)
            .put("coverage", coverage?.toJson()?.let { JSONObject(it) })
            .put("lastCaptureError", lastError)
        val manifestFile = File(rootDir, "manifest.json")
        val manifestTemp = File(rootDir, "manifest.json.tmp")
        manifestTemp.writeText(manifest.toString(2))
        if (manifestFile.exists()) check(manifestFile.delete()) { "古いプロジェクト情報を置き換えられません" }
        check(manifestTemp.renameTo(manifestFile)) { "プロジェクト情報を確定できませんでした" }
        return rootDir
    }

    /** Deletes the working directory only after the writer has really stopped. */
    fun deleteTemporaryData() {
        closed = true
        io.shutdown()
        if (!io.awaitTermination(5, TimeUnit.SECONDS)) {
            io.shutdownNow()
            if (!io.awaitTermination(5, TimeUnit.SECONDS)) {
                throw IllegalStateException("保存処理が終了していないため、安全のためデータを削除しませんでした")
            }
        }
        check(rootDir.deleteRecursively() || !rootDir.exists()) { "一時データを削除できませんでした" }
    }

    /** Stops accepting frames and drains queued writes. Existing files are retained. */
    fun shutdown() {
        if (closed) return
        closed = true
        io.shutdown()
        if (!io.awaitTermination(5, TimeUnit.SECONDS)) {
            io.shutdownNow()
            io.awaitTermination(2, TimeUnit.SECONDS)
        }
    }

    private fun imageToJpeg(image: Image, quality: Int): ByteArray {
        require(image.format == ImageFormat.YUV_420_888) { "未対応のカメラ画像形式です" }
        val width = image.width and -2
        val height = image.height and -2
        require(width >= 2 && height >= 2) { "カメラ画像サイズが小さすぎます" }
        val ySize = width * height
        val nv21 = ByteArray(ySize + ySize / 2)
        val planes = image.planes
        require(planes.size >= 3) { "YUV画像のプレーンが不足しています" }
        copyPlane(planes[0].buffer, planes[0].rowStride, planes[0].pixelStride, width, height, nv21, 0)

        val u = planes[1]
        val v = planes[2]
        val uBuffer = u.buffer.duplicate()
        val vBuffer = v.buffer.duplicate()
        val uBase = uBuffer.position()
        val vBase = vBuffer.position()
        var output = ySize
        for (row in 0 until height / 2) {
            for (col in 0 until width / 2) {
                val vi = vBase + row * v.rowStride + col * v.pixelStride
                val ui = uBase + row * u.rowStride + col * u.pixelStride
                nv21[output++] = vBuffer.get(vi)
                nv21[output++] = uBuffer.get(ui)
            }
        }

        val outputStream = ByteArrayOutputStream()
        check(YuvImage(nv21, ImageFormat.NV21, width, height, null)
            .compressToJpeg(Rect(0, 0, width, height), quality, outputStream)) {
            "JPEG変換に失敗しました"
        }
        return outputStream.toByteArray()
    }

    private fun copyPlane(
        buffer: ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
        width: Int,
        height: Int,
        output: ByteArray,
        offset: Int
    ) {
        val source = buffer.duplicate()
        val base = source.position()
        var out = offset
        for (row in 0 until height) {
            val rowStart = base + row * rowStride
            for (col in 0 until width) {
                val index = rowStart + col * pixelStride
                require(index < source.limit()) { "YUV画像の行ストライドが不正です" }
                output[out++] = source.get(index)
            }
        }
    }

    companion object {
        const val MAX_SOURCE_FRAMES = 120
        private const val MAX_PENDING_WRITES = 3
        const val JPEG_QUALITY = 88

        private fun imageName(index: Int) = "frame_%04d.jpg".format(Locale.US, index)
        private fun sidecarName(index: Int) = "frame_%04d.json".format(Locale.US, index)
    }
}

data class ScanPoint(val x: Float, val y: Float, val z: Float, val confidence: Float)

object PLYWriter {
    fun write(points: List<ScanPoint>, output: OutputStream) {
        val valid = points.filter { it.x.isFinite() && it.y.isFinite() && it.z.isFinite() && it.confidence.isFinite() }
        val writer = output.bufferedWriter(Charsets.US_ASCII)
        writer.appendLine("ply")
        writer.appendLine("format ascii 1.0")
        writer.appendLine("comment Generated offline by Offline 3D Scanner")
        writer.appendLine("comment Sparse ARCore tracking points; not a surface mesh")
        writer.appendLine("element vertex ${valid.size}")
        writer.appendLine("property float x")
        writer.appendLine("property float y")
        writer.appendLine("property float z")
        writer.appendLine("property float confidence")
        writer.appendLine("end_header")
        for (point in valid) {
            writer.append(point.x.toString()).append(' ')
                .append(point.y.toString()).append(' ')
                .append(point.z.toString()).append(' ')
                .append(point.confidence.toString()).appendLine()
        }
        writer.flush()
    }
}
