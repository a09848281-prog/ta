package jp.a09848281.offline3dscan

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Offline multi-view stereo reconstruction from the captured RGB frames and ARCore camera poses.
 *
 * This is deliberately a CPU-bounded plane-sweep implementation for phones without a hardware depth sensor.
 * It produces a coloured triangle surface, not a claim of watertight CAD geometry. Low-confidence faces remain
 * in the mesh and are marked as under-observed so the viewer can hatch the actual triangles in red.
 */
class ReconstructionEngine {

    data class Result(
        val plyFile: File,
        val previewFile: File,
        val vertexCount: Int,
        val triangleCount: Int,
        val underObservedTriangles: Int,
        val keyFrameCount: Int
    ) {
        val underObservedPercent: Int
            get() = if (triangleCount == 0) 0 else (underObservedTriangles * 100f / triangleCount).roundToInt()
    }

    private data class Meta(
        val image: File,
        val index: Int,
        val translation: FloatArray,
        val rotation: FloatArray,
        val width: Int,
        val height: Int,
        val fx: Float,
        val fy: Float,
        val cx: Float,
        val cy: Float
    )

    private class CameraPose(
        val t: FloatArray,
        val q: FloatArray
    ) {
        fun cameraToWorld(x: Float, y: Float, z: Float): FloatArray {
            val out = FloatArray(3)
            cameraToWorldInto(x, y, z, out)
            return out
        }

        /** Allocation-free variant used in the inner stereo matching loop. */
        fun cameraToWorldInto(x: Float, y: Float, z: Float, out: FloatArray) {
            rotateInto(q[0], q[1], q[2], q[3], x, y, z, out)
            out[0] += t[0]
            out[1] += t[1]
            out[2] += t[2]
        }

        fun worldToCamera(x: Float, y: Float, z: Float): FloatArray {
            val out = FloatArray(3)
            worldToCameraInto(x, y, z, out)
            return out
        }

        /** Allocation-free inverse transform for repeated reprojection. */
        fun worldToCameraInto(x: Float, y: Float, z: Float, out: FloatArray) {
            rotateInto(-q[0], -q[1], -q[2], q[3], x - t[0], y - t[1], z - t[2], out)
        }

        fun forward(): FloatArray = rotate(q[0], q[1], q[2], q[3], 0f, 0f, -1f)

        companion object {
            private fun rotate(qx: Float, qy: Float, qz: Float, qw: Float, x: Float, y: Float, z: Float): FloatArray {
                val out = FloatArray(3)
                rotateInto(qx, qy, qz, qw, x, y, z, out)
                return out
            }

            private fun rotateInto(qx: Float, qy: Float, qz: Float, qw: Float, x: Float, y: Float, z: Float, out: FloatArray) {
                val tx = 2f * (qy * z - qz * y)
                val ty = 2f * (qz * x - qx * z)
                val tz = 2f * (qx * y - qy * x)
                out[0] = x + qw * tx + qy * tz - qz * ty
                out[1] = y + qw * ty + qz * tx - qx * tz
                out[2] = z + qw * tz + qx * ty - qy * tx
            }
        }
    }

    private class ImageFrame(
        val meta: Meta,
        val pose: CameraPose,
        val width: Int,
        val height: Int,
        val fx: Float,
        val fy: Float,
        val cx: Float,
        val cy: Float,
        val grey: ByteArray,
        val rgb: IntArray
    ) {
        fun sampleGrey(x: Float, y: Float): Float {
            if (x < 0f || y < 0f || x >= width - 1f || y >= height - 1f) return Float.NaN
            val x0 = x.toInt()
            val y0 = y.toInt()
            val dx = x - x0
            val dy = y - y0
            val a = (grey[y0 * width + x0].toInt() and 0xff).toFloat()
            val b = (grey[y0 * width + x0 + 1].toInt() and 0xff).toFloat()
            val c = (grey[(y0 + 1) * width + x0].toInt() and 0xff).toFloat()
            val d = (grey[(y0 + 1) * width + x0 + 1].toInt() and 0xff).toFloat()
            return (a * (1f - dx) + b * dx) * (1f - dy) + (c * (1f - dx) + d * dx) * dy
        }
    }

    private data class CandidateDepth(val depth: Float, val cost: Float, val support: Int)

    private class SurfaceBuilder(
        private val voxelSize: Float,
        private val maxVertices: Int,
        private val maxFaces: Int
    ) {
        private val positions = FloatArray(maxVertices * 3)
        private val red = IntArray(maxVertices)
        private val green = IntArray(maxVertices)
        private val blue = IntArray(maxVertices)
        private val samples = IntArray(maxVertices)
        private val supportSum = IntArray(maxVertices)
        private val supportSamples = IntArray(maxVertices)
        private val vertexMap = android.util.LongSparseArray<Int>()
        private val faces = IntArray(maxFaces * 3)
        private val faceSupport = ByteArray(maxFaces)
        private val faceTextureIds = IntArray(maxFaces)
        private val faceUvs = FloatArray(maxFaces * 6)
        private var vertices = 0
        private var faceCount = 0
        private val faceKeys = HashSet<Long>()

        fun addVertex(x: Float, y: Float, z: Float, colour: Int, support: Int): Int {
            if (!x.isFinite() || !y.isFinite() || !z.isFinite()) return -1
            val qx = (x / voxelSize).roundToInt()
            val qy = (y / voxelSize).roundToInt()
            val qz = (z / voxelSize).roundToInt()
            if (abs(qx) > 1_000_000 || abs(qy) > 1_000_000 || abs(qz) > 1_000_000) return -1
            val key = pack(qx, qy, qz)
            val found = vertexMap.get(key)
            val index = if (found != null) found else {
                if (vertices >= maxVertices) return -1
                val next = vertices++
                vertexMap.put(key, next)
                positions[next * 3] = x
                positions[next * 3 + 1] = y
                positions[next * 3 + 2] = z
                next
            }
            val oldSamples = samples[index]
            val nextSamples = oldSamples + 1
            // Incremental mean avoids retaining a second full position array.
            positions[index * 3] += (x - positions[index * 3]) / nextSamples
            positions[index * 3 + 1] += (y - positions[index * 3 + 1]) / nextSamples
            positions[index * 3 + 2] += (z - positions[index * 3 + 2]) / nextSamples
            red[index] += (colour ushr 16) and 0xff
            green[index] += (colour ushr 8) and 0xff
            blue[index] += colour and 0xff
            samples[index] = nextSamples
            supportSum[index] += support.coerceIn(0, 4)
            supportSamples[index]++
            return index
        }

        fun addFace(
            a0: Int, b0: Int, c0: Int, support: Int, textureId: Int,
            u0: Float, v0: Float, u1: Float, v1: Float, u2: Float, v2: Float
        ) {
            if (a0 < 0 || b0 < 0 || c0 < 0 || a0 == b0 || b0 == c0 || c0 == a0 || faceCount >= maxFaces) return
            var a = a0
            var b = b0
            var c = c0
            if (a > b) { val t = a; a = b; b = t }
            if (b > c) { val t = b; b = c; c = t }
            if (a > b) { val t = a; a = b; b = t }
            val key = (a.toLong() shl 42) or (b.toLong() shl 21) or c.toLong()
            if (faceKeys.contains(key)) return

            val ax = positions[a0 * 3]; val ay = positions[a0 * 3 + 1]; val az = positions[a0 * 3 + 2]
            val bx = positions[b0 * 3]; val by = positions[b0 * 3 + 1]; val bz = positions[b0 * 3 + 2]
            val cx = positions[c0 * 3]; val cy = positions[c0 * 3 + 1]; val cz = positions[c0 * 3 + 2]
            val ux = bx - ax; val uy = by - ay; val uz = bz - az
            val vx = cx - ax; val vy = cy - ay; val vz = cz - az
            val nx = uy * vz - uz * vy
            val ny = uz * vx - ux * vz
            val nz = ux * vy - uy * vx
            if (nx * nx + ny * ny + nz * nz < 1e-10f) return
            faceKeys.add(key)

            faces[faceCount * 3] = a0
            faces[faceCount * 3 + 1] = b0
            faces[faceCount * 3 + 2] = c0
            faceSupport[faceCount] = support.coerceIn(0, 4).toByte()
            faceTextureIds[faceCount] = textureId
            val uvOffset = faceCount * 6
            faceUvs[uvOffset] = u0
            faceUvs[uvOffset + 1] = v0
            faceUvs[uvOffset + 2] = u1
            faceUvs[uvOffset + 3] = v1
            faceUvs[uvOffset + 4] = u2
            faceUvs[uvOffset + 5] = v2
            faceCount++
        }

        fun vertexCount() = vertices
        fun triangleCount() = faceCount

        fun finish(): SurfaceMesh {
            val p = positions.copyOf(vertices * 3)
            val colours = IntArray(vertices)
            val support = ByteArray(vertices)
            for (i in 0 until vertices) {
                val count = samples[i].coerceAtLeast(1)
                colours[i] = ((red[i] / count).coerceIn(0, 255) shl 16) or
                    ((green[i] / count).coerceIn(0, 255) shl 8) or
                    (blue[i] / count).coerceIn(0, 255)
                support[i] = (supportSum[i] / supportSamples[i].coerceAtLeast(1)).coerceIn(0, 4).toByte()
            }
            return SurfaceMesh(
                p,
                colours,
                support,
                faces.copyOf(faceCount * 3),
                faceSupport.copyOf(faceCount),
                faceTextureIds.copyOf(faceCount),
                faceUvs.copyOf(faceCount * 6)
            )
        }

        private fun pack(x: Int, y: Int, z: Int): Long {
            val mask = 0x1fffffL
            return ((x.toLong() and mask) shl 42) or
                ((y.toLong() and mask) shl 21) or (z.toLong() and mask)
        }
    }

    private data class SurfaceMesh(
        val positions: FloatArray,
        val colours: IntArray,
        val vertexSupport: ByteArray,
        val faces: IntArray,
        val faceSupport: ByteArray,
        val faceTextureIds: IntArray,
        val faceUvs: FloatArray
    ) {
        val vertexCount get() = colours.size
        val triangleCount get() = faceSupport.size
        val underObservedCount get() = faceSupport.count { (it.toInt() and 0xff) < REQUIRED_SUPPORT }
    }

    fun build(
        projectDir: File,
        quality: ScanRenderer.Quality,
        isCancelled: () -> Boolean,
        onProgress: (String) -> Unit
    ): Result {
        fun checkCancelled() {
            if (isCancelled()) throw InterruptedException("再構築はキャンセルされました")
        }

        val framesDir = File(projectDir, "frames")
        val metadata = readMetadata(framesDir)
        if (metadata.size < 3) throw IllegalStateException("再構築には正常に保存された写真が3枚以上必要です。現在: ${metadata.size}枚")

        val profile = Profile.forQuality(quality)
        val selected = selectKeyFrames(metadata, profile.maxKeyFrames)
        if (selected.size < 3) {
            throw IllegalStateException("カメラの移動量が不足しています。対象物の周囲を少し離れて移動し、別角度から撮影してください。")
        }

        onProgress("写真を読み込んでいます… 0/${selected.size}")
        val images = ArrayList<ImageFrame>(selected.size)
        selected.forEachIndexed { index, meta ->
            checkCancelled()
            images += decode(meta, profile.maxImageSide)
            onProgress("写真を準備しています… ${index + 1}/${selected.size}")
        }

        val builder = SurfaceBuilder(profile.voxelSize, profile.maxVertices, profile.maxFaces)
        var processedViews = 0
        for (refIndex in images.indices) {
            checkCancelled()
            val reference = images[refIndex]
            val sources = selectSources(reference, images.filterIndexed { i, _ -> i != refIndex })
            if (sources.size < 2) {
                onProgress("視差のある別視点が足りないため、写真 ${refIndex + 1} をスキップ")
                continue
            }
            onProgress("深度を推定しています… 視点 ${refIndex + 1}/${images.size}")
            val depthMap = estimateDepth(reference, sources, profile, isCancelled)
            checkCancelled()
            integrateDepth(reference, depthMap, builder, profile)
            processedViews++
            onProgress("メッシュを統合しています… ${processedViews}/${images.size} / ${builder.triangleCount()} 面")
        }

        checkCancelled()
        if (builder.triangleCount() < MIN_TRIANGLES) {
            throw IllegalStateException(
                "十分な表面を再構築できませんでした。写真の重なり・視差・模様が不足しています。別角度から撮り直してください。"
            )
        }
        onProgress("メッシュと写真色を保存しています…")
        val mesh = builder.finish()
        val ply = File(projectDir, "surface_mesh.ply")
        val preview = File(projectDir, "mesh_preview.bin")
        writePlyAtomic(mesh, ply)
        writePreviewAtomic(mesh, preview, profile.maxPreviewTriangles)
        writeManifest(projectDir, mesh, selected.size, profile)
        onProgress("再構築完了: ${mesh.triangleCount} 面 / 未観測 ${mesh.underObservedCount} 面")
        return Result(ply, preview, mesh.vertexCount, mesh.triangleCount, mesh.underObservedCount, selected.size)
    }

    private data class Profile(
        val maxImageSide: Int,
        val maxKeyFrames: Int,
        val hypotheses: Int,
        val sampleStep: Int,
        val voxelSize: Float,
        val maxVertices: Int,
        val maxFaces: Int,
        val maxPreviewTriangles: Int
    ) {
        companion object {
            fun forQuality(q: ScanRenderer.Quality) = when (q) {
                ScanRenderer.Quality.LOW -> Profile(128, 4, 14, 2, 0.022f, 55_000, 90_000, 70_000)
                ScanRenderer.Quality.STANDARD -> Profile(160, 6, 18, 1, 0.014f, 130_000, 220_000, 140_000)
                ScanRenderer.Quality.HIGH -> Profile(224, 8, 22, 1, 0.009f, 230_000, 420_000, 220_000)
                ScanRenderer.Quality.MAXIMUM -> Profile(256, 10, 26, 1, 0.007f, 300_000, 560_000, 260_000)
            }
        }
    }

    private fun readMetadata(framesDir: File): List<Meta> {
        val jsonFiles = framesDir.listFiles { f -> f.isFile && f.name.endsWith(".json", true) }
            ?.sortedBy { it.name } ?: emptyList()
        val result = ArrayList<Meta>()
        for (json in jsonFiles) {
            try {
                val obj = JSONObject(json.readText())
                val imageName = json.name.removeSuffix(".json") + ".jpg"
                val image = File(framesDir, imageName)
                if (!image.isFile || image.length() < 1024L) continue
                val translation = obj.getJSONArray("translation")
                val rotation = obj.getJSONArray("rotationQuaternion")
                val width = obj.optInt("width", 0)
                val height = obj.optInt("height", 0)
                if (width <= 0 || height <= 0) continue
                val fxDefault = (max(width, height) / 2f) / kotlin.math.tan(Math.toRadians(33.0)).toFloat()
                val intrinsics = obj.optJSONObject("intrinsics")
                val fx = intrinsics?.optDouble("fx", fxDefault.toDouble())?.toFloat() ?: fxDefault
                val fy = intrinsics?.optDouble("fy", fxDefault.toDouble())?.toFloat() ?: fxDefault
                val cx = intrinsics?.optDouble("cx", width / 2.0)?.toFloat() ?: width / 2f
                val cy = intrinsics?.optDouble("cy", height / 2.0)?.toFloat() ?: height / 2f
                if (!fx.isFinite() || !fy.isFinite() || fx <= 0f || fy <= 0f) continue
                val t = FloatArray(3) { translation.getDouble(it).toFloat() }
                val q = FloatArray(4) { rotation.getDouble(it).toFloat() }
                val qNorm = sqrt(q.sumOf { it.toDouble() * it.toDouble() }).toFloat()
                if (qNorm < 0.5f || !qNorm.isFinite()) continue
                for (i in q.indices) q[i] /= qNorm
                if (t.any { !it.isFinite() } || q.any { !it.isFinite() }) continue
                val index = obj.optInt("frame", result.size + 1)
                result += Meta(image, index, t, q, width, height, fx, fy, cx, cy)
            } catch (_: Exception) {
                // A torn or invalid sidecar is ignored; other frames remain usable.
            }
        }
        return result
    }

    private fun selectKeyFrames(frames: List<Meta>, maximum: Int): List<Meta> {
        if (frames.size <= maximum) return frames
        val selected = ArrayList<Meta>()
        selected += frames.first()
        for (candidate in frames.drop(1)) {
            if (selected.size >= maximum) break
            val last = selected.last()
            val distance = distance(last.translation, candidate.translation)
            val angle = angleBetween(forward(last.rotation), forward(candidate.rotation))
            if (distance >= MIN_KEYFRAME_BASELINE || angle >= MIN_KEYFRAME_ROTATION_DEG) selected += candidate
        }
        if (selected.size < min(3, maximum)) {
            selected.clear()
            for (i in 0 until maximum) {
                val index = (i.toDouble() * (frames.size - 1) / (maximum - 1).coerceAtLeast(1)).roundToInt()
                val item = frames[index]
                if (selected.none { it.index == item.index }) selected += item
            }
        }
        return selected.sortedBy { it.index }
    }

    private fun decode(meta: Meta, maxSide: Int): ImageFrame {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(meta.image.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IllegalStateException("画像を読み込めません: ${meta.image.name}")
        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxSide * 1.5f) sample *= 2
        val bitmap = BitmapFactory.decodeFile(meta.image.absolutePath, BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }) ?: throw IllegalStateException("画像のデコードに失敗しました: ${meta.image.name}")
        val targetWidth = max(64, (bitmap.width.toFloat() * min(1f, maxSide / max(bitmap.width, bitmap.height).toFloat())).roundToInt())
        val targetHeight = max(64, (bitmap.height.toFloat() * min(1f, maxSide / max(bitmap.width, bitmap.height).toFloat())).roundToInt())
        val scaled = if (bitmap.width == targetWidth && bitmap.height == targetHeight) bitmap
            else Bitmap.createScaledBitmap(bitmap, targetWidth, targetHeight, true).also { bitmap.recycle() }
        val pixels = IntArray(targetWidth * targetHeight)
        scaled.getPixels(pixels, 0, targetWidth, 0, 0, targetWidth, targetHeight)
        scaled.recycle()
        val grey = ByteArray(pixels.size)
        for (i in pixels.indices) {
            val c = pixels[i]
            val r = (c ushr 16) and 0xff
            val g = (c ushr 8) and 0xff
            val b = c and 0xff
            grey[i] = ((r * 77 + g * 150 + b * 29) ushr 8).toByte()
        }
        val sx = targetWidth.toFloat() / meta.width
        val sy = targetHeight.toFloat() / meta.height
        return ImageFrame(
            meta,
            CameraPose(meta.translation, meta.rotation),
            targetWidth,
            targetHeight,
            meta.fx * sx,
            meta.fy * sy,
            meta.cx * sx,
            meta.cy * sy,
            grey,
            pixels
        )
    }

    private fun selectSources(reference: ImageFrame, candidates: List<ImageFrame>): List<ImageFrame> {
        val forward = reference.pose.forward()
        return candidates.mapNotNull { candidate ->
            val baseline = distance(reference.pose.t, candidate.pose.t)
            if (baseline < MIN_STEREO_BASELINE || baseline > MAX_STEREO_BASELINE) return@mapNotNull null
            val dot = dot(forward, candidate.pose.forward()).coerceIn(-1f, 1f)
            if (dot < MIN_FORWARD_DOT) return@mapNotNull null
            val score = dot * 0.7f + min(1f, baseline / 0.35f) * 0.3f
            candidate to score
        }.sortedByDescending { it.second }.take(MAX_SOURCE_VIEWS).map { it.first }
    }

    private fun estimateDepth(
        reference: ImageFrame,
        sources: List<ImageFrame>,
        profile: Profile,
        isCancelled: () -> Boolean
    ): DepthMap {
        val width = reference.width
        val height = reference.height
        val depth = FloatArray(width * height)
        val support = ByteArray(width * height)
        val inverseNear = 1f / MAX_DEPTH_METRES
        val inverseFar = 1f / MIN_DEPTH_METRES
        val patch = IntArray(9)
        // Reuse these scratch arrays for every pixel / depth / source image. Allocating arrays inside patchCost
        // creates tens of millions of short-lived objects on a phone and causes severe GC pressure.
        val sampleScratch = FloatArray(9)
        val worldScratch = FloatArray(3)
        val cameraScratch = FloatArray(3)

        var row = PATCH_RADIUS
        while (row < height - PATCH_RADIUS) {
            if (isCancelled()) throw InterruptedException("再構築はキャンセルされました")
            var col = PATCH_RADIUS
            while (col < width - PATCH_RADIUS) {
                val pixel = row * width + col
                var patchSum = 0f
                var patchSq = 0f
                var p = 0
                for (dy in -PATCH_RADIUS..PATCH_RADIUS) {
                    for (dx in -PATCH_RADIUS..PATCH_RADIUS) {
                        val value = (reference.grey[(row + dy) * width + col + dx].toInt() and 0xff).toFloat()
                        patch[p++] = value.toInt()
                        patchSum += value
                        patchSq += value * value
                    }
                }
                val patchVariance = patchSq / 9f - (patchSum / 9f) * (patchSum / 9f)
                if (patchVariance >= MIN_PATCH_VARIANCE) {
                    var bestCost = Float.POSITIVE_INFINITY
                    var secondCost = Float.POSITIVE_INFINITY
                    var bestDepth = 0f
                    var bestSupport = 0
                    for (hypothesis in 0 until profile.hypotheses) {
                        val inv = inverseNear + (inverseFar - inverseNear) * hypothesis / (profile.hypotheses - 1).toFloat()
                        val trialDepth = 1f / inv
                        var first = Float.POSITIVE_INFINITY
                        var second = Float.POSITIVE_INFINITY
                        var valid = 0
                        var good = 0
                        for (sourceIndex in sources.indices) {
                            val cost = patchCost(
                                reference, sources[sourceIndex], col, row, trialDepth, patch,
                                sampleScratch, worldScratch, cameraScratch
                            )
                            if (cost.isFinite()) {
                                valid++
                                if (cost < 0.48f) good++
                                if (cost < first) { second = first; first = cost }
                                else if (cost < second) second = cost
                            }
                        }
                        if (valid >= 2) {
                            val aggregate = (first + second) * 0.5f
                            if (aggregate < bestCost) {
                                secondCost = bestCost
                                bestCost = aggregate
                                bestDepth = trialDepth
                                bestSupport = good
                            } else if (aggregate < secondCost) {
                                secondCost = aggregate
                            }
                        }
                    }
                    val unique = secondCost.isInfinite() || secondCost - bestCost > 0.018f || bestCost < 0.09f
                    if (bestDepth > 0f && bestCost < MAX_MATCH_COST && unique && bestSupport >= 2) {
                        depth[pixel] = bestDepth
                        support[pixel] = bestSupport.coerceIn(0, 4).toByte()
                    }
                }
                col += profile.sampleStep
            }
            row += profile.sampleStep
        }
        return DepthMap(width, height, depth, support)
    }

    private fun patchCost(
        reference: ImageFrame,
        source: ImageFrame,
        x: Int,
        y: Int,
        zDepth: Float,
        referencePatch: IntArray,
        samples: FloatArray,
        worldScratch: FloatArray,
        cameraScratch: FloatArray
    ): Float {
        var sum = 0f
        var sumSq = 0f
        var index = 0
        for (dy in -PATCH_RADIUS..PATCH_RADIUS) {
            for (dx in -PATCH_RADIUS..PATCH_RADIUS) {
                val px = (x + dx - reference.cx) / reference.fx * zDepth
                val py = (reference.cy - (y + dy)) / reference.fy * zDepth
                reference.pose.cameraToWorldInto(px, py, -zDepth, worldScratch)
                source.pose.worldToCameraInto(worldScratch[0], worldScratch[1], worldScratch[2], cameraScratch)
                val forwardDepth = -cameraScratch[2]
                if (forwardDepth <= 0.05f) return Float.POSITIVE_INFINITY
                val u = source.fx * cameraScratch[0] / forwardDepth + source.cx
                val v = source.cy - source.fy * cameraScratch[1] / forwardDepth
                val value = source.sampleGrey(u, v)
                if (!value.isFinite()) return Float.POSITIVE_INFINITY
                samples[index] = value
                sum += value
                sumSq += value * value
                index++
            }
        }
        val meanRef = referencePatch.sum().toFloat() / 9f
        val meanSrc = sum / 9f
        var covariance = 0f
        var varianceRef = 0f
        var varianceSrc = 0f
        for (i in 0 until 9) {
            val a = referencePatch[i] - meanRef
            val b = samples[i] - meanSrc
            covariance += a * b
            varianceRef += a * a
            varianceSrc += b * b
        }
        if (varianceRef < MIN_PATCH_VARIANCE * 9f || varianceSrc < MIN_PATCH_VARIANCE * 9f) return Float.POSITIVE_INFINITY
        val correlation = (covariance / sqrt(varianceRef * varianceSrc)).coerceIn(-1f, 1f)
        return 1f - correlation
    }

    private data class DepthMap(
        val width: Int,
        val height: Int,
        val depth: FloatArray,
        val support: ByteArray
    )

    private fun integrateDepth(
        frame: ImageFrame,
        map: DepthMap,
        builder: SurfaceBuilder,
        profile: Profile
    ) {
        val w = map.width
        val h = map.height
        val step = profile.sampleStep
        val vertexIndices = IntArray(w * h) { -1 }
        for (y in PATCH_RADIUS until h - PATCH_RADIUS step step) {
            for (x in PATCH_RADIUS until w - PATCH_RADIUS step step) {
                val offset = y * w + x
                val d = map.depth[offset]
                if (d <= 0f) continue
                val cameraX = (x - frame.cx) / frame.fx * d
                val cameraY = (frame.cy - y) / frame.fy * d
                val world = frame.pose.cameraToWorld(cameraX, cameraY, -d)
                val support = map.support[offset].toInt() and 0xff
                val vertex = builder.addVertex(world[0], world[1], world[2], frame.rgb[offset], support)
                vertexIndices[offset] = vertex
            }
        }

        val relativeDepthLimit = 0.045f
        for (y in PATCH_RADIUS until h - PATCH_RADIUS - step step step) {
            for (x in PATCH_RADIUS until w - PATCH_RADIUS - step step step) {
                val a = y * w + x
                val b = a + step
                val c = a + step * w
                val d = c + step
                val ia = vertexIndices[a]; val ib = vertexIndices[b]
                val ic = vertexIndices[c]; val id = vertexIndices[d]
                if (ia < 0 || ib < 0 || ic < 0 || id < 0) continue
                val da = map.depth[a]; val db = map.depth[b]
                val dc = map.depth[c]; val dd = map.depth[d]
                val minD = min(min(da, db), min(dc, dd))
                val maxD = max(max(da, db), max(dc, dd))
                if (maxD - minD > max(0.035f, minD * relativeDepthLimit)) continue
                val support = min(
                    min(map.support[a].toInt() and 0xff, map.support[b].toInt() and 0xff),
                    min(map.support[c].toInt() and 0xff, map.support[d].toInt() and 0xff)
                )
                val u0 = x.toFloat() / (w - 1).coerceAtLeast(1)
                val v0 = y.toFloat() / (h - 1).coerceAtLeast(1)
                val u1 = (x + step).toFloat() / (w - 1).coerceAtLeast(1)
                val v1 = (y + step).toFloat() / (h - 1).coerceAtLeast(1)
                builder.addFace(ia, ic, ib, support, frame.meta.index, u0, v0, u0, v1, u1, v0)
                builder.addFace(ib, ic, id, support, frame.meta.index, u1, v0, u0, v1, u1, v1)
            }
        }
    }

    private fun writePlyAtomic(mesh: SurfaceMesh, destination: File) {
        val temp = File(destination.parentFile, destination.name + ".tmp")
        BufferedOutputStream(FileOutputStream(temp), 256 * 1024).use { out ->
            out.write(
                ("ply\nformat binary_little_endian 1.0\n" +
                    "comment Offline 3D Scanner multi-view stereo surface\n" +
                    "comment RGB values are reprojected from captured photos\n" +
                    "element vertex ${mesh.vertexCount}\n" +
                    "property float x\nproperty float y\nproperty float z\n" +
                    "property uchar red\nproperty uchar green\nproperty uchar blue\n" +
                    "property uchar support_views\n" +
                    "element face ${mesh.triangleCount}\n" +
                    "property list uchar int vertex_indices\nproperty uchar support_views\n" +
                    "end_header\n").toByteArray(Charsets.US_ASCII)
            )
            for (i in 0 until mesh.vertexCount) {
                writeFloatLe(out, mesh.positions[i * 3])
                writeFloatLe(out, mesh.positions[i * 3 + 1])
                writeFloatLe(out, mesh.positions[i * 3 + 2])
                val color = mesh.colours[i]
                out.write((color ushr 16) and 0xff)
                out.write((color ushr 8) and 0xff)
                out.write(color and 0xff)
                out.write(mesh.vertexSupport[i].toInt() and 0xff)
            }
            for (i in 0 until mesh.triangleCount) {
                out.write(3)
                writeIntLe(out, mesh.faces[i * 3])
                writeIntLe(out, mesh.faces[i * 3 + 1])
                writeIntLe(out, mesh.faces[i * 3 + 2])
                out.write(mesh.faceSupport[i].toInt() and 0xff)
            }
        }
        if (destination.exists() && !destination.delete()) throw IllegalStateException("古いメッシュを置き換えられません")
        if (!temp.renameTo(destination)) throw IllegalStateException("メッシュPLYを保存できません")
    }

    /**
     * Writes a render-ready triangle stream. Each face carries its source photo id and per-corner UV coordinates,
     * so the viewer can project the original captured photographs as real textures rather than relying only on
     * interpolated vertex colours.
     */
    private fun writePreviewAtomic(mesh: SurfaceMesh, destination: File, maximumTriangles: Int) {
        val temp = File(destination.parentFile, destination.name + ".tmp")
        val stride = max(1, ceil(mesh.triangleCount.toDouble() / maximumTriangles).toInt())
        val previewCount = (mesh.triangleCount + stride - 1) / stride
        DataOutputStream(BufferedOutputStream(FileOutputStream(temp), 256 * 1024)).use { out ->
            writeIntLe(out, PREVIEW_MAGIC)
            writeIntLe(out, previewCount)
            var face = 0
            while (face < mesh.triangleCount) {
                writeIntLe(out, mesh.faceTextureIds[face])
                val support = mesh.faceSupport[face].toInt() and 0xff
                val coverage = if (support >= REQUIRED_SUPPORT) 1f else 0f
                for (corner in 0..2) {
                    val vertex = mesh.faces[face * 3 + corner]
                    writeFloatLe(out, mesh.positions[vertex * 3])
                    writeFloatLe(out, mesh.positions[vertex * 3 + 1])
                    writeFloatLe(out, mesh.positions[vertex * 3 + 2])
                    val colour = mesh.colours[vertex]
                    writeFloatLe(out, ((colour ushr 16) and 0xff) / 255f)
                    writeFloatLe(out, ((colour ushr 8) and 0xff) / 255f)
                    writeFloatLe(out, (colour and 0xff) / 255f)
                    writeFloatLe(out, coverage)
                    val uvOffset = face * 6 + corner * 2
                    writeFloatLe(out, mesh.faceUvs[uvOffset])
                    writeFloatLe(out, mesh.faceUvs[uvOffset + 1])
                }
                face += stride
            }
        }
        if (destination.exists() && !destination.delete()) throw IllegalStateException("古いプレビューを置き換えられません")
        if (!temp.renameTo(destination)) throw IllegalStateException("3Dプレビューを保存できません")
    }

    private fun writeManifest(projectDir: File, mesh: SurfaceMesh, keyFrames: Int, profile: Profile) {
        val coverage = if (mesh.triangleCount == 0) 0 else
            100 - (mesh.underObservedCount * 100 / mesh.triangleCount)
        val json = JSONObject()
            .put("formatVersion", 2)
            .put("geometry", "local_multi_view_stereo_triangle_mesh")
            .put("colourMode", "per_vertex_photo_colour")
            .put("textureMode", "per_triangle_source_photo_uv")
            .put("textureAtlas", false)
            .put("textureSourceCount", keyFrames)
            .put("vertexCount", mesh.vertexCount)
            .put("triangleCount", mesh.triangleCount)
            .put("underObservedTriangles", mesh.underObservedCount)
            .put("surfaceObservationPercent", coverage)
            .put("keyFrameCount", keyFrames)
            .put("reconstructionResolution", profile.maxImageSide)
            .put("depthHypotheses", profile.hypotheses)
            .put("localOnly", true)
        val destination = File(projectDir, "surface_manifest.json")
        val temp = File(projectDir, "surface_manifest.json.tmp")
        temp.writeText(json.toString(2))
        if (destination.exists()) destination.delete()
        if (!temp.renameTo(destination)) throw IllegalStateException("再構築情報を保存できません")
    }

    private fun forward(rotation: FloatArray): FloatArray =
        CameraPose(floatArrayOf(0f, 0f, 0f), rotation).forward()

    private fun distance(a: FloatArray, b: FloatArray): Float =
        sqrt((a[0] - b[0]) * (a[0] - b[0]) + (a[1] - b[1]) * (a[1] - b[1]) + (a[2] - b[2]) * (a[2] - b[2]))

    private fun dot(a: FloatArray, b: FloatArray): Float = a[0] * b[0] + a[1] * b[1] + a[2] * b[2]

    private fun angleBetween(a: FloatArray, b: FloatArray): Float =
        Math.toDegrees(acos(dot(a, b).coerceIn(-1f, 1f).toDouble())).toFloat()

    private fun writeIntLe(out: java.io.OutputStream, value: Int) {
        out.write(value and 0xff)
        out.write((value ushr 8) and 0xff)
        out.write((value ushr 16) and 0xff)
        out.write((value ushr 24) and 0xff)
    }

    private fun writeFloatLe(out: java.io.OutputStream, value: Float) =
        writeIntLe(out, java.lang.Float.floatToIntBits(value))

    private data class Unused(val buffer: ByteBuffer)

    companion object {
        private const val PREVIEW_MAGIC = 0x314D334F // bytes "O3M1" in little-endian
        private const val MIN_KEYFRAME_BASELINE = 0.045f
        private const val MIN_KEYFRAME_ROTATION_DEG = 6.0f
        private const val MIN_STEREO_BASELINE = 0.035f
        private const val MAX_STEREO_BASELINE = 1.4f
        private const val MIN_FORWARD_DOT = 0.18f
        private const val MAX_SOURCE_VIEWS = 3
        private const val MIN_DEPTH_METRES = 0.18f
        private const val MAX_DEPTH_METRES = 3.5f
        private const val PATCH_RADIUS = 1
        private const val MIN_PATCH_VARIANCE = 24f
        private const val MAX_MATCH_COST = 0.46f
        private const val REQUIRED_SUPPORT = 3
        private const val MIN_TRIANGLES = 80
    }
}
