package com.suzerain.arabiclauncher

import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

class MainActivity : AppCompatActivity() {

    companion object {
        private const val GAME_PACKAGE = "com.torporgames.suzerain"
    }

    private lateinit var tvGameStatus: TextView
    private lateinit var btnPatchInstalled: MaterialButton
    private lateinit var btnPickApk: MaterialButton
    private lateinit var btnInstall: MaterialButton
    private lateinit var progressBar: ProgressBar
    private lateinit var tvProgress: TextView
    private lateinit var tvLog: TextView
    private lateinit var scrollLog: ScrollView

    private var installedApkPath: String? = null
    private var finalSignedApk: File? = null

    private val pickApkLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            startPatchingFromUri(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvGameStatus = findViewById(R.id.tvGameStatus)
        btnPatchInstalled = findViewById(R.id.btnPatchInstalled)
        btnPickApk = findViewById(R.id.btnPickApk)
        btnInstall = findViewById(R.id.btnInstall)
        progressBar = findViewById(R.id.progressBar)
        tvProgress = findViewById(R.id.tvProgress)
        tvLog = findViewById(R.id.tvLog)
        scrollLog = findViewById(R.id.scrollLog)

        if (!Python.isStarted()) {
            Python.start(AndroidPlatform(this))
        }

        checkInstalledGame()

        btnPatchInstalled.setOnClickListener {
            installedApkPath?.let { path ->
                startPatchingFromFile(File(path), isTempCopy = false)
            }
        }

        btnPickApk.setOnClickListener {
            pickApkLauncher.launch(arrayOf("application/vnd.android.package-archive"))
        }

        btnInstall.setOnClickListener {
            finalSignedApk?.let { installApk(it) }
        }
    }

    private fun checkInstalledGame() {
        try {
            val appInfo = packageManager.getApplicationInfo(GAME_PACKAGE, 0)
            val splits = appInfo.splitSourceDirs
            if (splits.isNullOrEmpty()) {
                installedApkPath = appInfo.sourceDir
                tvGameStatus.text = "تم اكتشاف Suzerain مثبتة (APK كامل) وجاهزة للاستخراج التلقائي."
                btnPatchInstalled.isEnabled = true
            } else {
                installedApkPath = null
                tvGameStatus.text = "اللعبة مثبتة كـ Split APK (حزم مقسمة). يرجى اختيار ملف Suzerain.apk الكامل يدوياً."
                btnPatchInstalled.isEnabled = false
            }
        } catch (_: PackageManager.NameNotFoundException) {
            installedApkPath = null
            tvGameStatus.text = "اللعبة غير مثبتة حالياً. اختر ملف Suzerain.apk من جهازك للبدء."
            btnPatchInstalled.isEnabled = false
        }
    }

    private fun startPatchingFromUri(uri: Uri) {
        setBusy(true)
        appendLog("Reading APK from SAF URI...")
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val tempInput = File(cacheDir, "input_source.apk")
                contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(tempInput).use { output ->
                        input.copyTo(output, bufferSize = 64 * 1024)
                    }
                } ?: throw IllegalStateException("Cannot open selected APK")
                runPipeline(tempInput, deleteInputAfter = true)
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    appendLog("ERROR: ${e.message}")
                    setBusy(false)
                }
            }
        }
    }

    private fun startPatchingFromFile(file: File, isTempCopy: Boolean) {
        setBusy(true)
        appendLog("Using installed APK: ${file.absolutePath}")
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                runPipeline(file, deleteInputAfter = isTempCopy)
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    appendLog("ERROR: ${e.message}")
                    setBusy(false)
                }
            }
        }
    }

    private suspend fun runPipeline(inputApk: File, deleteInputAfter: Boolean) {
        val py = Python.getInstance()
        val patcher = py.getModule("patcher")

        val assetsDir = File(filesDir, "patcher_assets").apply { mkdirs() }
        val assetNames = listOf(
            "translations_cache.json",
            "bundle_map.json",
            "ui_targets.json",
            "locaid_targets.json"
        )
        for (name in assetNames) {
            val dest = File(assetsDir, name)
            if (!dest.exists()) {
                assets.open(name).use { inp ->
                    FileOutputStream(dest).use { out -> inp.copyTo(out) }
                }
            }
        }

        updateProgress(5, "تهيئة محرك التعريب...")
        val initStatus = patcher.callAttr("init_assets", assetsDir.absolutePath).toString()
        appendLog("Python init: $initStatus")

        val targetBundles = patcher.callAttr("get_target_bundles")
            .asList()
            .map { it.toString() }
            .toSet()

        appendLog("Target bundles count: ${targetBundles.size}")

        val alignedApk = File(cacheDir, "suzerain_aligned.apk")
        val outputDir = File(filesDir, "output").apply { mkdirs() }
        val signedApk = File(outputDir, "Suzerain_Arabic_Signed.apk")
        if (alignedApk.exists()) alignedApk.delete()
        if (signedApk.exists()) signedApk.delete()

        ZipFile(inputApk).use { zip ->
            val entries = zip.entries().toList()
            val total = entries.size.coerceAtLeast(1)

            AlignedApkWriter(alignedApk).use { writer ->
                entries.forEachIndexed { idx, entry ->
                    val name = entry.name
                    if (entry.isDirectory || name.startsWith("META-INF/")) {
                        return@forEachIndexed
                    }

                    val method = if (entry.method == ZipEntry.STORED) {
                        ZipEntry.STORED
                    } else {
                        ZipEntry.DEFLATED
                    }

                    val matchedKey = targetBundles.firstOrNull { key ->
                        name == key || name.endsWith("/$key")
                    }

                    if (matchedKey != null) {
                        appendLog("Patching: $matchedKey")
                        val origBytes = zip.getInputStream(entry).use { it.readBytes() }
                        val patchedObj = patcher.callAttr("patch_bundle", origBytes, matchedKey)
                        val patchedBytes = patchedObj.toJava(ByteArray::class.java)
                        appendLog(" -> ${origBytes.size}B => ${patchedBytes.size}B")
                        writer.writeEntryBytes(name, method, patchedBytes)
                    } else {
                        zip.getInputStream(entry).use { stream ->
                            writer.writeEntryFromStream(name, method, stream)
                        }
                    }

                    if (idx % 25 == 0 || matchedKey != null) {
                        val pct = 10 + ((idx * 75) / total)
                        updateProgress(pct, "معالجة الحزم (${idx + 1}/$total)...")
                    }
                }
            }
        }

        if (deleteInputAfter && inputApk.exists()) {
            inputApk.delete()
        }

        updateProgress(90, "توقيع الـ APK بـ ApkSigner...")
        appendLog("Signing APK with v1+v2+v3...")
        ApkSignerHelper.signApk(this, alignedApk, signedApk)
        alignedApk.delete()

        finalSignedApk = signedApk
        updateProgress(100, "اكتمل التعريب والتوقيع بنجاح!")
        appendLog("Output ready: ${signedApk.name} (${signedApk.length() / (1024 * 1024)} MB)")

        withContext(Dispatchers.Main) {
            setBusy(false)
            btnInstall.visibility = View.VISIBLE
            installApk(signedApk)
        }
    }

    private fun installApk(apkFile: File) {
        val uri = FileProvider.getUriForFile(
            this,
            "${packageName}.fileprovider",
            apkFile
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        startActivity(intent)
    }

    private fun setBusy(busy: Boolean) {
        btnPatchInstalled.isEnabled = !busy && installedApkPath != null
        btnPickApk.isEnabled = !busy
        progressBar.visibility = if (busy) View.VISIBLE else View.GONE
        tvProgress.visibility = View.VISIBLE
    }

    private suspend fun updateProgress(pct: Int, msg: String) {
        withContext(Dispatchers.Main) {
            progressBar.progress = pct
            tvProgress.text = "$pct% - $msg"
        }
    }

    private fun appendLog(line: String) {
        runOnUiThread {
            tvLog.append("$line\n")
            scrollLog.post { scrollLog.fullScroll(View.FOCUS_DOWN) }
        }
    }
}
