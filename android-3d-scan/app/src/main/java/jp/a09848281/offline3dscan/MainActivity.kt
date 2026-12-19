package jp.a09848281.offline3dscan

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.opengl.GLSurfaceView
import android.widget.FrameLayout
import android.view.Gravity
import android.os.Bundle
import android.view.Surface
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import com.google.ar.core.Config
import com.google.ar.core.Session
import java.io.IOException

class MainActivity : Activity() {
    private lateinit var glView: GLSurfaceView
    private lateinit var coverageView: CoverageOverlayView
    private lateinit var renderer: ScanRenderer
    private lateinit var statusText: TextView
    private lateinit var countText: TextView
    private lateinit var startButton: Button
    private lateinit var stopButton: Button
    private lateinit var saveButton: Button
    private lateinit var exportButton: Button
    private lateinit var discardButton: Button
    private lateinit var buildModelButton: Button
    private lateinit var viewModelButton: Button
    private lateinit var exportMeshButton: Button
    private lateinit var exportTexturedObjButton: Button
    private lateinit var buildProgressText: TextView
    private lateinit var qualitySpinner: Spinner

    private var arSession: Session? = null
    private var currentStore: ScanDataStore? = null
    private var scanning = false
    private var isSaving = false
    @Volatile private var isBuildingModel = false
    @Volatile private var cancelReconstruction = false
    private var selectedQuality = ScanRenderer.Quality.STANDARD
    private var projectSaved = false
    private var builtPreviewFile: java.io.File? = null
    private var builtPlyFile: java.io.File? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.WHITE
        window.navigationBarColor = Color.WHITE
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility =
            View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR

        buildUi()
        updateControls()

        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)) {
            showError("この端末ではカメラを利用できません。")
            startButton.isEnabled = false
        }
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(8))
            setBackgroundColor(Color.WHITE)
        }
        val title = TextView(this).apply {
            text = "Offline 3D Scanner"
            textSize = 20f
            setTextColor(Color.rgb(25, 25, 25))
            setTypeface(null, android.graphics.Typeface.BOLD)
        }
        statusText = TextView(this).apply {
            text = "開始を押すとオフラインスキャンを開始します。"
            textSize = 13f
            setTextColor(Color.rgb(80, 80, 80))
            setPadding(0, dp(4), 0, 0)
        }
        countText = TextView(this).apply {
            text = "点群 0 点　/　画像 0 枚"
            textSize = 12f
            setTextColor(Color.rgb(100, 100, 100))
            setPadding(0, dp(2), 0, 0)
        }
        header.addView(title)
        header.addView(statusText)
        header.addView(countText)
        root.addView(header)

        glView = GLSurfaceView(this).apply {
            setEGLContextClientVersion(2)
            preserveEGLContextOnPause = true
            renderer = ScanRenderer(
                displayRotation = { currentDisplayRotation() },
                statusCallback = { message, points, frames, coverage ->
                    runOnUiThread {
                        statusText.text = message
                        countText.text = "点群 ${points} 点　/　画像 ${frames} 枚　/　方向 ${coverage.observedPercent}% 観測"
                        coverageView.update(coverage)
                        // The async frame writer updates the successfully-saved frame count after stopScan().
                        // Refresh controls here so the Build button becomes available when three photos land.
                        if (::buildModelButton.isInitialized) updateControls()
                    }
                }
            )
            setRenderer(renderer)
            renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
        }
        val cameraStack = FrameLayout(this)
        cameraStack.addView(glView, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))
        coverageView = CoverageOverlayView(this)
        val coverageParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            dp(116),
            Gravity.TOP
        ).apply {
            setMargins(dp(4), dp(4), dp(4), 0)
        }
        cameraStack.addView(coverageView, coverageParams)
        root.addView(cameraStack, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ))

        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(12))
            setBackgroundColor(Color.WHITE)
        }
        qualitySpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                listOf("低品質", "標準品質", "高品質", "最高品質")
            )
            setSelection(1)
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    selectedQuality = when (position) {
                        0 -> ScanRenderer.Quality.LOW
                        2 -> ScanRenderer.Quality.HIGH
                        3 -> ScanRenderer.Quality.MAXIMUM
                        else -> ScanRenderer.Quality.STANDARD
                    }
                    if (::renderer.isInitialized) renderer.setQuality(selectedQuality)
                }
                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            }
        }
        controls.addView(qualitySpinner)

        val firstRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        startButton = makeButton("開始") { startScan() }
        stopButton = makeButton("終了") { stopScan(byLifecycle = false) }
        firstRow.addView(startButton, weightedButtonParams())
        firstRow.addView(stopButton, weightedButtonParams())
        controls.addView(firstRow)

        val secondRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        saveButton = makeButton("内部保存") { saveToInternalStorage() }
        exportButton = makeButton("PLY書き出し") { requestPlyExport() }
        secondRow.addView(saveButton, weightedButtonParams())
        secondRow.addView(exportButton, weightedButtonParams())
        controls.addView(secondRow)

        discardButton = makeButton("未保存データを破棄") { discardUnsavedScan() }
        controls.addView(discardButton)

        val buildRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        buildModelButton = makeButton("3Dモデル再構築") { startReconstruction() }
        viewModelButton = makeButton("3Dモデル表示") { openMeshPreview() }
        buildRow.addView(buildModelButton, weightedButtonParams())
        buildRow.addView(viewModelButton, weightedButtonParams())
        controls.addView(buildRow)

        exportMeshButton = makeButton("再構築メッシュPLYを書き出し") { requestMeshExport() }
        controls.addView(exportMeshButton)
        exportTexturedObjButton = makeButton("写真テクスチャ付きOBJ ZIPを書き出し") { requestTexturedObjExport() }
        controls.addView(exportTexturedObjButton)

        buildProgressText = TextView(this).apply {
            text = "撮影を終了すると、写真から端末内でメッシュを再構築できます。"
            textSize = 11f
            setTextColor(Color.rgb(85, 95, 105))
            setPadding(dp(3), dp(5), dp(3), dp(2))
        }
        controls.addView(buildProgressText)

        val note = TextView(this).apply {
            text = "赤い斜線は複数視点の裏付けが不足する面です。3D表示とOBJ ZIPには撮影写真のUVテクスチャを使用します。PLYには頂点カラーを保存します。"
            textSize = 11f
            setTextColor(Color.rgb(110, 110, 110))
            setPadding(dp(2), dp(3), dp(2), 0)
        }
        controls.addView(note)
        root.addView(controls)
        setContentView(root)
    }

    private fun makeButton(label: String, action: () -> Unit): Button = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 14f
        setOnClickListener { action() }
    }

    private fun weightedButtonParams() = LinearLayout.LayoutParams(
        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
    ).apply { setMargins(dp(3), dp(3), dp(3), dp(3)) }

    private fun startScan() {
        if (scanning) return
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQUEST_CAMERA)
            return
        }

        if (currentStore != null && !projectSaved &&
            (renderer.snapshotPoints().isNotEmpty() || (currentStore?.frameCount ?: 0) > 0)) {
            showError("前回の未保存スキャンがあります。先に内部保存・モデル再構築・または破棄を行ってください。")
            return
        }

        try {
            val session = arSession ?: Session(this).also { arSession = it }
            val config = Config(session).apply {
                updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
                planeFindingMode = Config.PlaneFindingMode.DISABLED
                lightEstimationMode = Config.LightEstimationMode.DISABLED
            }
            session.configure(config)
            if (currentStore != null && !projectSaved) currentStore?.deleteTemporaryData()
            currentStore = ScanDataStore(this)
            builtPreviewFile = null
            builtPlyFile = null
            projectSaved = false
            renderer.clearPoints()
            renderer.setQuality(selectedQuality)
            renderer.setStore(currentStore)
            session.resume()
            glView.queueEvent {
                renderer.attachSession(session)
                renderer.setArPaused(false)
                renderer.setScanActive(true)
            }
            glView.requestRender()
            scanning = true
            updateControls()
            statusText.text = "カメラを追跡しています。物体の周囲をゆっくり移動してください。"
        } catch (e: Exception) {
            scanning = false
            updateControls()
            showError(arCoreErrorMessage(e))
        }
    }

    private fun stopScan(byLifecycle: Boolean) {
        if (!scanning) return
        scanning = false
        glView.queueEvent {
            renderer.setScanActive(false)
            renderer.setArPaused(true)
        }
        try {
            arSession?.pause()
        } catch (_: Exception) {
        }
        updateControls()
        val suffix = if (byLifecycle) "画面が閉じたため安全停止しました。" else "スキャンを終了しました。"
        statusText.text = "$suffix 内部保存またはPLY書き出しを選択してください。"
    }

    private fun saveToInternalStorage() {
        if (scanning || isSaving || isBuildingModel) return
        val store = currentStore ?: run {
            showError("保存するスキャンデータがありません。")
            return
        }
        val snapshot = renderer.snapshotPoints()
        if (snapshot.size < MIN_EXPORT_POINTS && store.frameCount < 3) {
            showError("保存できる点群・写真が不足しています。対象をゆっくり撮影してください。")
            return
        }
        isSaving = true
        updateControls()
        buildProgressText.text = "写真とプロジェクト情報を安全に保存しています…"
        Thread({
            try {
                val folder = store.saveProject(snapshot, selectedQuality.name, renderer.coverageSnapshot())
                store.shutdown()
                runOnUiThread {
                    projectSaved = true
                    isSaving = false
                    builtPreviewFile = java.io.File(folder, "mesh_preview.bin").takeIf { it.isFile }
                    builtPlyFile = java.io.File(folder, "surface_mesh.ply").takeIf { it.isFile }
                    buildProgressText.text = "内部保存しました: ${folder.name}"
                    statusText.text = "スキャンデータを端末内に保存しました。"
                    updateControls()
                    Toast.makeText(this, "アプリ内に保存しました", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    isSaving = false
                    updateControls()
                    showError("保存に失敗しました: ${e.localizedMessage ?: e.javaClass.simpleName}")
                }
            }
        }, "offline-scan-save").start()
    }

    private fun discardUnsavedScan() {
        if (scanning || isSaving || isBuildingModel) return
        if (projectSaved) {
            showError("保存済みデータはこの画面から削除しません。")
            return
        }
        val store = currentStore ?: run {
            showError("破棄する未保存データがありません。")
            return
        }
        isSaving = true
        updateControls()
        statusText.text = "未保存データを安全に破棄しています…"
        Thread({
            try {
                store.deleteTemporaryData()
                runOnUiThread {
                    if (currentStore === store) currentStore = null
                    glView.queueEvent { renderer.clearPoints() }
                    builtPreviewFile = null
                    builtPlyFile = null
                    projectSaved = false
                    isSaving = false
                    countText.text = "点群 0 点　/　画像 0 枚"
                    statusText.text = "未保存スキャンを破棄しました。"
                    updateControls()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    isSaving = false
                    updateControls()
                    showError("一時データを安全に削除できませんでした: ${e.localizedMessage ?: e.javaClass.simpleName}")
                }
            }
        }, "offline-scan-discard").start()
    }

    private fun startReconstruction() {
        if (scanning || isSaving) {
            showError("再構築の前にスキャン・保存を終了してください。")
            return
        }
        if (isBuildingModel) {
            cancelReconstruction = true
            buildProgressText.text = "再構築のキャンセルを要求しました…"
            return
        }
        val store = currentStore ?: run {
            showError("再構築するスキャンプロジェクトがありません。")
            return
        }
        if (store.frameCount < 3) {
            showError("写真が3枚未満です。対象の周囲をゆっくり移動して撮影してください。")
            return
        }
        cancelReconstruction = false
        isBuildingModel = true
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        buildModelButton.text = "再構築をキャンセル"
        buildProgressText.text = "端末内で複数画像の視差を解析しています…"
        updateControls()

        Thread({
            try {
                store.awaitIdle()
                val result = ReconstructionEngine().build(
                    store.rootDir,
                    selectedQuality,
                    { cancelReconstruction },
                    { message -> runOnUiThread { buildProgressText.text = message } }
                )
                runOnUiThread {
                    builtPreviewFile = result.previewFile
                    builtPlyFile = result.plyFile
                    buildProgressText.text =
                        "完成: ${java.text.NumberFormat.getIntegerInstance().format(result.vertexCount)}頂点 / ${java.text.NumberFormat.getIntegerInstance().format(result.triangleCount)}面 / 未観測 ${result.underObservedPercent}%"
                    statusText.text = "端末内の3D再構築が完了しました。赤い斜線は撮影情報が不足する表面です。"
                    Toast.makeText(this, "3Dメッシュを作成しました", Toast.LENGTH_SHORT).show()
                }
            } catch (e: InterruptedException) {
                runOnUiThread { buildProgressText.text = "再構築をキャンセルしました。撮影データは残っています。" }
            } catch (e: Exception) {
                runOnUiThread {
                    buildProgressText.text = "再構築できませんでした: ${e.localizedMessage ?: e.javaClass.simpleName}"
                    showError("再構築に失敗しました: ${e.localizedMessage ?: e.javaClass.simpleName}")
                }
            } finally {
                runOnUiThread {
                    isBuildingModel = false
                    cancelReconstruction = false
                    buildModelButton.text = "3Dモデル再構築"
                    window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    updateControls()
                }
            }
        }, "offline-mvs-reconstruction").start()
    }

    private fun openMeshPreview() {
        val file = builtPreviewFile?.takeIf { it.isFile }
            ?: currentStore?.let { java.io.File(it.rootDir, "mesh_preview.bin").takeIf { f -> f.isFile } }
        if (file == null) {
            showError("先に3Dモデルを再構築してください。")
            return
        }
        startActivity(Intent(this, MeshPreviewActivity::class.java).putExtra(
            MeshPreviewActivity.EXTRA_PREVIEW_PATH, file.absolutePath
        ))
    }

    private fun requestMeshExport() {
        val file = builtPlyFile?.takeIf { it.isFile }
            ?: currentStore?.let { java.io.File(it.rootDir, "surface_mesh.ply").takeIf { f -> f.isFile } }
        if (file == null) {
            showError("先に3Dモデルを再構築してください。")
            return
        }
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/octet-stream"
            putExtra(Intent.EXTRA_TITLE, "offline_surface_mesh.ply")
        }
        @Suppress("DEPRECATION")
        startActivityForResult(intent, REQUEST_CREATE_MESH_PLY)
    }

    private fun requestTexturedObjExport() {
        val projectDir = builtPreviewFile?.parentFile
            ?: currentStore?.rootDir?.takeIf { java.io.File(it, "mesh_preview.bin").isFile }
        if (projectDir == null || !java.io.File(projectDir, "mesh_preview.bin").isFile) {
            showError("先に3Dモデルを再構築してください。")
            return
        }
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/zip"
            putExtra(Intent.EXTRA_TITLE, "offline_textured_surface_obj.zip")
        }
        @Suppress("DEPRECATION")
        startActivityForResult(intent, REQUEST_CREATE_TEXTURED_OBJ)
    }

    private fun requestPlyExport() {
        if (scanning) {
            showError("先にスキャンを終了してください。")
            return
        }
        if (renderer.snapshotPoints().size < MIN_EXPORT_POINTS) {
            showError("書き出せる点群がありません。")
            return
        }
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/octet-stream"
            putExtra(Intent.EXTRA_TITLE, "offline_scan.ply")
        }
        @Suppress("DEPRECATION")
        startActivityForResult(intent, REQUEST_CREATE_PLY)
    }


    @Deprecated("Handled for compatibility with the platform document picker")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if ((requestCode != REQUEST_CREATE_PLY && requestCode != REQUEST_CREATE_MESH_PLY &&
                requestCode != REQUEST_CREATE_TEXTURED_OBJ) || resultCode != RESULT_OK) return
        val uri: Uri = data?.data ?: return

        // Resolve the source before leaving the UI thread; actual image scaling / OBJ writing may take a while.
        val meshFile = if (requestCode == REQUEST_CREATE_MESH_PLY) {
            builtPlyFile?.takeIf { it.isFile }
                ?: currentStore?.let { store -> java.io.File(store.rootDir, "surface_mesh.ply").takeIf { it.isFile } }
        } else null
        val projectDir = if (requestCode == REQUEST_CREATE_TEXTURED_OBJ) {
            builtPreviewFile?.parentFile
                ?: currentStore?.rootDir?.takeIf { java.io.File(it, "mesh_preview.bin").isFile }
        } else null
        val pointSnapshot = if (requestCode == REQUEST_CREATE_PLY) renderer.snapshotPoints() else emptyList()

        if (requestCode == REQUEST_CREATE_MESH_PLY && meshFile == null) {
            showError("再構築メッシュが見つかりません")
            return
        }
        if (requestCode == REQUEST_CREATE_TEXTURED_OBJ &&
            (projectDir == null || !java.io.File(projectDir, "mesh_preview.bin").isFile)) {
            showError("写真テクスチャ付きプレビューが見つかりません")
            return
        }

        isSaving = true
        updateControls()
        statusText.text = "ファイルを書き出しています…"
        Thread({
            try {
                val output = contentResolver.openOutputStream(uri)
                    ?: throw IOException("保存先を開けませんでした")
                output.use { stream ->
                    when (requestCode) {
                        REQUEST_CREATE_TEXTURED_OBJ -> TexturedObjExporter.writeZip(projectDir!!, stream)
                        REQUEST_CREATE_MESH_PLY -> meshFile!!.inputStream().use { input -> input.copyTo(stream) }
                        else -> PLYWriter.write(pointSnapshot, stream)
                    }
                }
                runOnUiThread {
                    isSaving = false
                    updateControls()
                    val message = when (requestCode) {
                        REQUEST_CREATE_TEXTURED_OBJ -> "写真テクスチャ付きOBJ ZIPを書き出しました"
                        REQUEST_CREATE_MESH_PLY -> "表面メッシュPLYを書き出しました"
                        else -> "点群PLYを書き出しました"
                    }
                    statusText.text = message
                    Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    isSaving = false
                    updateControls()
                    showError("ファイル書き出しに失敗しました: ${e.localizedMessage ?: e.javaClass.simpleName}")
                }
            }
        }, "offline-scan-export").start()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_CAMERA) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) startScan()
            else showError("カメラ権限が必要です。Android設定から許可してください。")
        }
    }

    override fun onResume() {
        super.onResume()
        glView.onResume()
        if (scanning) {
            try {
                arSession?.resume()
                renderer.setArPaused(false)
            } catch (e: Exception) {
                stopScan(byLifecycle = true)
                showError(arCoreErrorMessage(e))
            }
        }
    }

    override fun onPause() {
        if (scanning) stopScan(byLifecycle = true)
        try {
            arSession?.pause()
        } catch (_: Exception) {
        }
        glView.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        try {
            arSession?.close()
        } catch (_: Exception) {
        }
        arSession = null
        currentStore?.shutdown()
        super.onDestroy()
    }

    private fun updateControls() {
        if (!::startButton.isInitialized) return
        startButton.isEnabled = !scanning && !isSaving && !isBuildingModel
        stopButton.isEnabled = scanning
        saveButton.isEnabled = !scanning && !isSaving && !isBuildingModel && currentStore != null && !projectSaved
        exportButton.isEnabled = !scanning && !isSaving && !isBuildingModel && renderer.snapshotPoints().isNotEmpty()
        discardButton.isEnabled = !scanning && !isSaving && !isBuildingModel && currentStore != null && !projectSaved
        qualitySpinner.isEnabled = !scanning && !isSaving && !isBuildingModel
        buildModelButton.isEnabled = !scanning && !isSaving && currentStore != null &&
            (currentStore?.frameCount ?: 0) >= 3
        viewModelButton.isEnabled = builtPreviewFile?.isFile == true ||
            currentStore?.let { java.io.File(it.rootDir, "mesh_preview.bin").isFile } == true
        exportMeshButton.isEnabled = !isSaving && !isBuildingModel && (
            builtPlyFile?.isFile == true ||
                currentStore?.let { java.io.File(it.rootDir, "surface_mesh.ply").isFile } == true
            )
        exportTexturedObjButton.isEnabled = !isSaving && !isBuildingModel && (
            builtPreviewFile?.isFile == true ||
                currentStore?.let { java.io.File(it.rootDir, "mesh_preview.bin").isFile } == true
            )
    }

    private fun currentDisplayRotation(): Int = when (windowManager.defaultDisplay.rotation) {
        Surface.ROTATION_90 -> Surface.ROTATION_90
        Surface.ROTATION_180 -> Surface.ROTATION_180
        Surface.ROTATION_270 -> Surface.ROTATION_270
        else -> Surface.ROTATION_0
    }

    private fun arCoreErrorMessage(error: Exception): String {
        val detail = error.localizedMessage ?: error.javaClass.simpleName
        return "ARCoreを起動できません。Google Play開発者サービス（AR）が端末に導入済みで、利用可能か確認してください。詳細: $detail"
    }

    private fun showError(message: String) {
        statusText.text = message
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val REQUEST_CAMERA = 4101
        private const val REQUEST_CREATE_PLY = 4102
        private const val REQUEST_CREATE_MESH_PLY = 4103
        private const val REQUEST_CREATE_TEXTURED_OBJ = 4104
        private const val MIN_EXPORT_POINTS = 20
    }
}
