package jp.a09848281.offline3dscan

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.media.Image
import com.google.ar.core.Pose
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** App-private temporary scan data. No network I/O is performed. */
class ScanDataStore(context: Context) {
    private val root = File(context.filesDir, "scan_work/${System.currentTimeMillis()}")
    private val framesDir = File(root, "frames")
    private val io: ExecutorService = Executors.newSingleThreadExecutor()
    private val frameCounter = AtomicInteger(0)

    init {
        check(framesDir.mkdirs() || framesDir.isDirectory) {
            "スキャン用フォルダを作成できませんでした"
        }
    }

    val frameCount: Int get() = frameCounter.get()

    /** Queue a low-rate source image and camera pose for later reconstruction work. */
    fun capture(frameImage: Image, pose: Pose) {
        val number = frameCounter.incrementAndGet()
        if (number > MAX_SOURCE_FRAMES) {
            frameCounter.decrementAndGet()
            frameImage.close()
            return
        }

        try {
            io.execute {
                try {
                    val jpeg = imageToJpeg(frameImage, JPEG_QUALITY)
                    File(framesDir, "frame_%04d.jpg".format(Locale.US, number)).writeBytes(jpeg)
                    val t = pose.translation
                    val q = pose.rotationQuaternion
                    val metadata = """{"frame":$number,"translation":[${t[0]},${t[1]},${t[2]}],"rotationQuaternion":[${q[0]},${q[1]},${q[2]},${q[3]}]}"""
                    File(framesDir, "frame_%04d.json".format(Locale.US, number)).writeText(metadata)
                } catch (_: Exception) {
                    // A failed source frame does not invalidate the collected point cloud.
                } finally {
                    frameImage.close()
                }
            }
        } catch (e: Exception) {
            frameImage.close()
        }
    }

    fun saveProject(points: List<ScanPoint>, quality: String, coverage: CoverageSnapshot? = null): File {
        io.submit { }.get() // Finish queued frame writes before writing the manifest.
        val model = File(root, "pointcloud.ply")
        model.outputStream().use { PLYWriter.write(points, it) }
        val manifest = """{
          "formatVersion": 1,
          "quality": "${quality.replace("\"", "")}",
          "vertexCount": ${points.size},
          "sourceFrameCount": ${frameCount},
          "geometry": "sparse_arcore_feature_point_cloud",
          "hasMesh": false,
          "hasTexture": false,
          "coverage": ${coverage?.toJson() ?: "null"}
        }""".trimIndent()
        File(root, "manifest.json").writeText(manifest)
        return root
    }

    fun deleteTemporaryData() {
        io.shutdown()
        if (!io.awaitTermination(2, TimeUnit.SECONDS)) io.shutdownNow()
        root.deleteRecursively()
    }

    fun shutdown() {
        io.shutdown()
        if (!io.awaitTermination(2, TimeUnit.SECONDS)) io.shutdownNow()
    }

    private fun imageToJpeg(image: Image, quality: Int): ByteArray {
        require(image.format == ImageFormat.YUV_420_888) { "未対応のカメラ画像形式です" }
        val width = image.width
        val height = image.height
        val ySize = width * height
        val nv21 = ByteArray(ySize + (width * height / 2))
        val planes = image.planes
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
            val rowStart = row * rowStride
            for (col in 0 until width) {
                output[out++] = source.get(base + rowStart + col * pixelStride)
            }
        }
    }

    companion object {
        const val MAX_SOURCE_FRAMES = 120
        const val JPEG_QUALITY = 72
    }
}

data class ScanPoint(val x: Float, val y: Float, val z: Float, val confidence: Float)

object PLYWriter {
    fun write(points: List<ScanPoint>, output: OutputStream) {
        val writer = output.bufferedWriter(Charsets.US_ASCII)
        writer.appendLine("ply")
        writer.appendLine("format ascii 1.0")
        writer.appendLine("comment Generated offline by Offline 3D Scanner")
        writer.appendLine("comment Sparse ARCore tracking points; not a watertight surface mesh")
        writer.appendLine("element vertex ${points.size}")
        writer.appendLine("property float x")
        writer.appendLine("property float y")
        writer.appendLine("property float z")
        writer.appendLine("property float confidence")
        writer.appendLine("end_header")
        for (point in points) {
            writer.append(point.x.toString()).append(' ')
                .append(point.y.toString()).append(' ')
                .append(point.z.toString()).append(' ')
                .append(point.confidence.toString()).appendLine()
        }
        writer.flush()
    }
}
