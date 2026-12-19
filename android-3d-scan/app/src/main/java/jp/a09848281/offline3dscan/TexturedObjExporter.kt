package jp.a09848281.offline3dscan

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.BufferedWriter
import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Exports the reconstructed preview as an OBJ + MTL + reduced source-photo set.
 * Every triangle keeps its source photo and the three projected UV coordinates recorded by reconstruction.
 */
object TexturedObjExporter {
    private const val MAGIC = 0x314D334F
    private const val FLOATS_PER_VERTEX = 9
    private const val MAX_TRIANGLES = 260_000
    private const val MAX_TEXTURE_SIDE = 2048

    fun writeZip(projectDir: File, destination: OutputStream) {
        val preview = File(projectDir, "mesh_preview.bin")
        require(preview.isFile && preview.length() >= 8L) { "再構築プレビューがありません。先に3Dモデルを作成してください。" }
        val textureIds = readTextureIds(preview)
        require(textureIds.isNotEmpty()) { "テクスチャを参照する面がありません。" }

        ZipOutputStream(destination.buffered()).use { zip ->
            zip.setLevel(java.util.zip.Deflater.BEST_SPEED)
            writeMaterialFile(zip, textureIds)
            for (id in textureIds) {
                val source = File(projectDir, "frames/frame_%04d.jpg".format(Locale.US, id))
                require(source.isFile) { "撮影画像が見つかりません: ${source.name}" }
                writeReducedPhoto(zip, source, id)
            }
            writeObjFile(zip, preview)
            zip.finish()
        }
    }

    private fun readTextureIds(file: File): List<Int> {
        DataInputStream(file.inputStream().buffered()).use { input ->
            require(readIntLe(input) == MAGIC) { "プレビュー形式が一致しません。" }
            val triangles = readIntLe(input)
            require(triangles in 1..MAX_TRIANGLES) { "面数が不正です: $triangles" }
            val expected = 8L + triangles.toLong() * (4L + 3L * FLOATS_PER_VERTEX * 4L)
            require(expected == file.length()) { "プレビューデータが途中で切れています。" }
            val ids = LinkedHashSet<Int>()
            repeat(triangles) {
                ids += readIntLe(input)
                repeat(3 * FLOATS_PER_VERTEX) { input.readInt() }
            }
            return ids.toList()
        }
    }

    private fun writeMaterialFile(zip: ZipOutputStream, ids: List<Int>) {
        zip.putNextEntry(ZipEntry("offline_surface_mesh.mtl"))
        val writer = BufferedWriter(OutputStreamWriter(zip, Charsets.UTF_8))
        for (id in ids) {
            writer.appendLine("newmtl photo_$id")
            writer.appendLine("Ka 1.0 1.0 1.0")
            writer.appendLine("Kd 1.0 1.0 1.0")
            writer.appendLine("Ks 0.0 0.0 0.0")
            writer.appendLine("d 1.0")
            writer.appendLine("illum 1")
            writer.appendLine("map_Kd textures/frame_%04d.jpg".format(Locale.US, id))
            writer.appendLine()
        }
        writer.flush()
        zip.closeEntry()
    }

    private fun writeReducedPhoto(zip: ZipOutputStream, source: File, id: Int) {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(source.absolutePath, bounds)
        require(bounds.outWidth > 0 && bounds.outHeight > 0) { "撮影画像を読み込めません: ${source.name}" }
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= MAX_TEXTURE_SIDE) sample *= 2
        val original = BitmapFactory.decodeFile(source.absolutePath, BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }) ?: throw IllegalStateException("撮影画像のデコードに失敗しました: ${source.name}")
        val scale = minOf(1f, MAX_TEXTURE_SIDE / maxOf(original.width, original.height).toFloat())
        val bitmap = if (scale < 1f) Bitmap.createScaledBitmap(
            original,
            (original.width * scale).toInt().coerceAtLeast(1),
            (original.height * scale).toInt().coerceAtLeast(1),
            true
        ).also { original.recycle() } else original

        zip.putNextEntry(ZipEntry("textures/frame_%04d.jpg".format(Locale.US, id)))
        try {
            check(bitmap.compress(Bitmap.CompressFormat.JPEG, 92, zip)) { "テクスチャ画像を書き出せません: ${source.name}" }
        } finally {
            bitmap.recycle()
            zip.closeEntry()
        }
    }

    private fun writeObjFile(zip: ZipOutputStream, preview: File) {
        zip.putNextEntry(ZipEntry("offline_surface_mesh.obj"))
        val writer = BufferedWriter(OutputStreamWriter(zip, Charsets.UTF_8), 256 * 1024)
        writer.appendLine("# Offline 3D Scanner - photo-projected multi-view surface")
        writer.appendLine("mtllib offline_surface_mesh.mtl")
        writer.appendLine("o OfflineSurface")
        var vertexIndex = 1
        var currentMaterial = Int.MIN_VALUE
        var currentGroup = ""

        DataInputStream(FileInputStream(preview).buffered(256 * 1024)).use { input ->
            require(readIntLe(input) == MAGIC) { "プレビュー形式が一致しません。" }
            val triangles = readIntLe(input)
            repeat(triangles) {
                val textureId = readIntLe(input)
                // Reuse fixed scratch arrays; a large OBJ can contain hundreds of thousands of faces.
                val positions = FloatArray(9)
                val uvs = FloatArray(6)
                var observed = true
                for (corner in 0..2) {
                    val positionOffset = corner * 3
                    val uvOffset = corner * 2
                    positions[positionOffset] = readFloatLe(input)
                    positions[positionOffset + 1] = readFloatLe(input)
                    positions[positionOffset + 2] = readFloatLe(input)
                    // Vertex colour is retained in the preview / PLY; OBJ uses the source photograph material.
                    repeat(3) { readFloatLe(input) }
                    if (readFloatLe(input) < 0.5f) observed = false
                    uvs[uvOffset] = readFloatLe(input)
                    uvs[uvOffset + 1] = 1f - readFloatLe(input) // OBJ texture V origin is bottom-left.
                }

                if (textureId != currentMaterial) {
                    writer.appendLine("usemtl photo_$textureId")
                    currentMaterial = textureId
                }
                val group = if (observed) "observed_surface" else "insufficient_multi_view_support"
                if (group != currentGroup) {
                    writer.appendLine("g $group")
                    currentGroup = group
                }
                for (corner in 0..2) {
                    val positionOffset = corner * 3
                    val uvOffset = corner * 2
                    writer.append("v ").append(positions[positionOffset].toString()).append(' ')
                        .append(positions[positionOffset + 1].toString()).append(' ')
                        .append(positions[positionOffset + 2].toString()).appendLine()
                    writer.append("vt ").append(uvs[uvOffset].coerceIn(0f, 1f).toString()).append(' ')
                        .append(uvs[uvOffset + 1].coerceIn(0f, 1f).toString()).appendLine()
                }
                writer.append("f ")
                    .append("$vertexIndex/$vertexIndex ")
                    .append("${vertexIndex + 1}/${vertexIndex + 1} ")
                    .append("${vertexIndex + 2}/${vertexIndex + 2}")
                    .appendLine()
                vertexIndex += 3
            }
        }
        writer.flush()
        zip.closeEntry()
    }

    private fun readIntLe(input: DataInputStream): Int =
        input.readUnsignedByte() or
            (input.readUnsignedByte() shl 8) or
            (input.readUnsignedByte() shl 16) or
            (input.readUnsignedByte() shl 24)

    private fun readFloatLe(input: DataInputStream): Float = Float.fromBits(readIntLe(input))
}
