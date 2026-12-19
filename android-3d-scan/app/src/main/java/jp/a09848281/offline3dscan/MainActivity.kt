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
    private lateinit var qualitySpinner: Spinner

    private var arSession: Session? = null
    private var currentStore: ScanDataStore? = null
    private var scanning = false
    private var selectedQuality = ScanRenderer.Quality.STANDARD
    private var projectSaved = false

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

        val note = TextView(this).apply {
            text = "現在の出力は疎な特徴点PLYです。表面メッシュ・テクスチャは未実装です。"
            textSize = 11f
            setTextColor(Color.rgb(110, 110, 110))
            setPadding(dp(2), dp(5), dp(2), 0)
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

        if (currentStore != null && !projectSaved && renderer.snapshotPoints().isNotEmpty()) {
            showError("前回の未保存スキャンがあります。先に内部保存・PLY書き出し、または破棄を行ってください。")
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
        if (scanning) return
        val store = currentStore ?: run {
            showError("保存するスキャンデータがありません。")
            return
        }
        val snapshot = renderer.snapshotPoints()
        if (snapshot.size < MIN_EXPORT_POINTS) {
            showError("点群が少なすぎます。対象をゆっくり撮影してから終了してください。")
            return
        }
        try {
            val folder = store.saveProject(snapshot, selectedQuality.name, renderer.coverageSnapshot())
            store.shutdown()
            projectSaved = true
            updateControls()
            statusText.text = "内部保存しました: ${folder.name}"
            Toast.makeText(this, "アプリ内に保存しました", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            showError("保存に失敗しました: ${e.localizedMessage ?: e.javaClass.simpleName}")
        }
    }

    private fun discardUnsavedScan() {
        if (scanning) return
        if (projectSaved) {
            showError("保存済みデータはこの画面から削除しません。")
            return
        }
        currentStore?.deleteTemporaryData()
        currentStore = null
        renderer.clearPoints()
        projectSaved = false
        countText.text = "点群 0 点　/　画像 0 枚"
        statusText.text = "未保存スキャンを破棄しました。"
        updateControls()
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
        if (requestCode != REQUEST_CREATE_PLY || resultCode != RESULT_OK) return
        val uri: Uri = data?.data ?: return
        try {
            val output = contentResolver.openOutputStream(uri)
                ?: throw IOException("保存先を開けませんでした")
            output.use { PLYWriter.write(renderer.snapshotPoints(), it) }
            Toast.makeText(this, "PLYを書き出しました", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            showError("PLY書き出しに失敗しました: ${e.localizedMessage ?: e.javaClass.simpleName}")
        }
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
        startButton.isEnabled = !scanning
        stopButton.isEnabled = scanning
        saveButton.isEnabled = !scanning && currentStore != null && !projectSaved
        exportButton.isEnabled = !scanning && renderer.snapshotPoints().isNotEmpty()
        discardButton.isEnabled = !scanning && currentStore != null && !projectSaved
        qualitySpinner.isEnabled = !scanning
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
        private const val MIN_EXPORT_POINTS = 20
    }
}
