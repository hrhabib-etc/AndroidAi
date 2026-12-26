package com.hrhabib.androidai

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.res.ColorStateList
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.OpenableColumns
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import com.google.mlkit.genai.common.FeatureStatus
import com.hrhabib.androidai.inference.BackendKind
import com.hrhabib.androidai.inference.ChatMessage
import com.hrhabib.androidai.inference.EngineHolder
import com.hrhabib.androidai.inference.GEMINI_NANO_MODEL_ID
import com.hrhabib.androidai.inference.GenerationParams
import com.hrhabib.androidai.inference.NativeLlama
import com.hrhabib.androidai.inference.backendKindForModelFile
import com.hrhabib.androidai.service.GatewayService
import com.hrhabib.androidai.service.GatewayState
import com.hrhabib.androidai.util.AndroidDeviceInfo
import com.hrhabib.androidai.util.LogBus
import com.hrhabib.androidai.util.NetworkInfo
import java.io.File
import java.io.IOException
import java.security.SecureRandom
import java.util.concurrent.Executors

/**
 * Single-screen native UI (framework Views, zero AndroidX):
 * device profile -> recommended model -> download/import -> load ->
 * generation settings -> start gateway -> test chat + logs.
 */
class MainActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())
    private val executor = Executors.newCachedThreadPool()
    private val prefs by lazy { getSharedPreferences("androidai", MODE_PRIVATE) }
    private val store: ModelStore by lazy { ModelStore(File(filesDir, "models")) }

    @Volatile
    private var downloadInProgress = false

    @Volatile
    private var downloadCancelled = false

    @Volatile
    private var generating = false

    private var localModelFiles: List<File> = emptyList()
    private var statusRunnable: Runnable? = null

    /** GGUF presets + Google AI Edge presets in one picker list. */
    private val allPresets: List<ModelPreset> by lazy {
        ModelCatalog.PRESETS + GoogleModelCatalog.PRESETS
    }

    /** Backend currently chosen in the load card (drives file lists). */
    private var currentBackend: BackendKind = BackendKind.LLAMA

    /** Last probed Gemini Nano/AICore status text, for the info line. */
    @Volatile
    private var nanoStatusText: String? = null

    // ---- UI references (assigned in buildUi) ----
    private lateinit var tvStatus: TextView
    private lateinit var tvDevice: TextView
    private lateinit var spPreset: Spinner
    private lateinit var tvPresetInfo: TextView
    private lateinit var btnDownload: Button
    private lateinit var pbDownload: ProgressBar
    private lateinit var tvDownload: TextView
    private lateinit var btnImport: Button
    private lateinit var spLocal: Spinner
    private lateinit var tvLocalInfo: TextView
    private lateinit var btnLoad: Button
    private lateinit var btnUnload: Button
    private val backendChips = mutableListOf<Pair<BackendKind, Button>>()
    private lateinit var rootScroll: ScrollView
    private lateinit var loadCardView: View
    private lateinit var etContext: EditText
    private lateinit var etThreads: EditText
    private lateinit var etTemp: EditText
    private lateinit var etMaxTokens: EditText
    private lateinit var etPort: EditText
    private lateinit var etApiKey: EditText
    private lateinit var tvEndpoint: TextView
    private lateinit var btnToggleServer: Button
    private lateinit var etChat: EditText
    private lateinit var btnSend: Button
    private lateinit var chatList: LinearLayout
    private lateinit var chatScroll: ScrollView
    private var typingRunnable: Runnable? = null
    private lateinit var tvLog: TextView

    private val logListener: (String) -> Unit = { line ->
        handler.post { appendLogLine(line) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()

        // Install the multi-backend router (llama.cpp / Gemini Nano /
        // LiteRT-LM / MediaPipe) shared with the foreground service,
        // so the gateway and this screen always drive the same engine.
        EngineHolder.init(this)

        // Restore the backend chosen in a previous session.
        currentBackend = prefs.getString("backend", null)
            ?.let { name -> BackendKind.entries.firstOrNull { it.name == name } }
            ?: BackendKind.LLAMA
        refreshBackendChips()

        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
        }

        // Device profile + recommendation, straight from the real phone config.
        val profile = AndroidDeviceInfo.profile(this)
        val rec = DeviceRecommender.recommend(profile)
        tvDevice.text =
            "Device        : " + profile.deviceModel + "\n" +
                "RAM           : " + String.format(java.util.Locale.US, "%.1f GB", profile.totalRamGb) + "\n" +
                "CPU cores     : " + profile.cpuCores + "\n" +
                "Architecture  : " + profile.abi + "\n" +
                "Android       : " + profile.androidVersion + "\n\n" +
                "Recommended   : " + rec.preset.displayName + "\n" +
                "Context       : " + rec.contextSize + " tokens   ·   Threads: " + rec.threads + "\n" +
                rec.note
        spPreset.setSelection(ModelCatalog.PRESETS.indexOf(rec.preset).coerceAtLeast(0))

        // Restore saved settings (falling back to the recommendation).
        etContext.setText(prefs.getString("ctx", rec.contextSize.toString()))
        etThreads.setText(prefs.getString("threads", rec.threads.toString()))
        etTemp.setText(prefs.getString("temp", "0.7"))
        etMaxTokens.setText(prefs.getString("maxTokens", "512"))
        etPort.setText(prefs.getString("port", "8080"))
        etApiKey.setText(prefs.getString("apiKey", ""))

        LogBus.addListener(logListener)
        val recent = LogBus.recent()
        if (recent.isNotEmpty()) tvLog.text = recent.joinToString("\n")

        refreshLocalModels()
        updatePresetInfo()
        updateModelInfo()
        updateStatusUi()

        val engine = EngineHolder.engine
        if (engine.nativeAvailable) {
            val version = try {
                NativeLlama.nativeVersion()
            } catch (_: Exception) {
                "?"
            }
            LogBus.log("Native llama.cpp engine ready (version: $version)")
        } else {
            LogBus.log("Native engine NOT built into this APK (stub). Fetch llama.cpp via scripts/fetch-llama.sh and rebuild for real on-device inference.")
        }
        if (currentBackend == BackendKind.GEMINI_NANO) {
            probeNanoStatus()
        }
        LogBus.log("Device: ${profile.deviceModel} · ${String.format(java.util.Locale.US, "%.1f", profile.totalRamGb)} GB RAM · ${profile.cpuCores} cores · ${profile.abi}")

        val updater = object : Runnable {
            override fun run() {
                updateStatusUi()
                handler.postDelayed(this, 2000)
            }
        }
        statusRunnable = updater
        handler.post(updater)
    }

    override fun onPause() {
        super.onPause()
        savePrefs()
    }

    override fun onDestroy() {
        statusRunnable?.let { handler.removeCallbacks(it) }
        LogBus.removeListener(logListener)
        executor.shutdownNow()
        super.onDestroy()
    }

    // ------------------------------------------------------------------
    // UI construction (programmatic views: lightweight, no layout XML)
    // ------------------------------------------------------------------

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(18), dp(16), dp(24))
        }

        // Brand header: adaptive launcher icon + name/tagline.
        val brandRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val logo = ImageView(this).apply {
            setImageResource(R.mipmap.ic_launcher_round)
            contentDescription = "AndroidAi logo"
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        brandRow.addView(logo, LinearLayout.LayoutParams(dp(56), dp(56)))
        val brandTexts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        brandTexts.addView(TextView(this).apply {
            text = "AndroidAi Gateway"
            setTextSize(24f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(col(TEXT))
        })
        brandTexts.addView(TextView(this).apply {
            text = "100% on-device LLM · OpenAI-compatible LAN API"
            setTextSize(12.5f)
            setTextColor(col(SECONDARY))
        })
        brandRow.addView(
            brandTexts,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { leftMargin = dp(12) },
        )
        root.addView(brandRow)
        root.addView(TextView(this).apply {
            text = "Runs a model locally on this phone — llama.cpp (GGUF), Google " +
                "Gemini Nano (AICore), LiteRT-LM or MediaPipe — and serves an " +
                "OpenAI-compatible API on your Wi-Fi for other devices."
            setTextSize(13f)
            setTextColor(col(SECONDARY))
            setLineSpacing(0f, 1.25f)
        }, matchParams(top = 10))
        tvStatus = TextView(this).apply {
            setTextSize(13f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        root.addView(tvStatus, matchParams(top = 12))
        spacer(root, 14)

        // Device card
        val deviceCard = card(root, "This phone")
        tvDevice = TextView(this).apply {
            setTextSize(13.5f)
            setTextColor(col(TEXT))
            setLineSpacing(0f, 1.35f)
            typeface = Typeface.MONOSPACE
        }
        deviceCard.addView(tvDevice)
        spacer(root, 12)

        // Download card
        val downloadCard = card(root, "1 · Download a model (sized for this phone)")
        spPreset = styledSpinner(allPresets.map { it.displayName })
        downloadCard.addView(spPreset, matchParams())
        tvPresetInfo = bodyText("", 13f, SECONDARY)
        downloadCard.addView(tvPresetInfo, matchParams(top = 8))
        btnDownload = actionButton("Download model", ACCENT, DARK_TEXT)
        downloadCard.addView(btnDownload, matchParams(top = 10))
        pbDownload = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            visibility = View.GONE
        }
        downloadCard.addView(pbDownload, matchParams(top = 10))
        tvDownload = bodyText("", 12.5f, SECONDARY)
        downloadCard.addView(tvDownload, matchParams(top = 4))
        downloadCard.addView(bodyText("— or bring your own model file —", 12f, SECONDARY).apply {
            gravity = Gravity.CENTER
        }, matchParams(top = 12))
        btnImport = actionButton("Import .gguf / .litertlm / .task…", CARD, TEXT, stroke = true)
        downloadCard.addView(btnImport, matchParams(top = 6))
        spacer(root, 12)

        // Load card
        val loadCard = card(root, "2 · Load model on this phone")
        loadCardView = loadCard
        loadCard.addView(bodyText("AI backend", 12f, SECONDARY), matchParams(top = 2))
        // Segmented backend picker (Material 3 ButtonGroup style):
        // every backend stays visible, one tap to switch.
        val chipRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (kind in BackendKind.entries) {
            val chip = Button(this).apply {
                text = backendChipLabel(kind)
                setTextSize(12.5f)
                isAllCaps = false
                setPadding(dp(6), dp(8), dp(6), dp(8))
                setOnClickListener { onBackendChipClicked(kind) }
            }
            val first = backendChips.isEmpty()
            backendChips.add(kind to chip)
            chipRow.addView(
                chip,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (!first) leftMargin = dp(6)
                },
            )
        }
        loadCard.addView(chipRow, matchParams(top = 6))
        refreshBackendChips()
        spLocal = styledSpinner(listOf("(no models yet)"))
        loadCard.addView(spLocal, matchParams(top = 8))
        tvLocalInfo = bodyText("", 13f, SECONDARY)
        loadCard.addView(tvLocalInfo, matchParams(top = 8))
        val loadRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        btnLoad = actionButton("Load model", ACCENT, DARK_TEXT)
        btnUnload = actionButton("Unload", CARD, TEXT, stroke = true)
        loadRow.addView(btnLoad, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 2f).apply {
            rightMargin = dp(8)
        })
        loadRow.addView(btnUnload, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        loadCard.addView(loadRow, matchParams(top = 10))
        spacer(root, 12)

        // Generation settings card
        val genCard = card(root, "Generation settings")
        val row1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val colCtx = labelledField("Context size (tokens)", InputType.TYPE_CLASS_NUMBER)
        val colThreads = labelledField("CPU threads", InputType.TYPE_CLASS_NUMBER)
        etContext = colCtx.second
        etThreads = colThreads.second
        row1.addView(colCtx.first, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) })
        row1.addView(colThreads.first, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        genCard.addView(row1, matchParams())
        val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val colTemp = labelledField("Temperature (0–2)", InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)
        val colMax = labelledField("Max reply tokens", InputType.TYPE_CLASS_NUMBER)
        etTemp = colTemp.second
        etMaxTokens = colMax.second
        row2.addView(colTemp.first, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) })
        row2.addView(colMax.first, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        genCard.addView(row2, matchParams(top = 8))
        genCard.addView(bodyText("Context/threads apply when you load the model. Bigger context = more RAM.", 12f, SECONDARY), matchParams(top = 8))
        spacer(root, 12)

        // Server card
        val serverCard = card(root, "3 · Expose AI gateway on Wi-Fi")
        val portField = labelledField("Port", InputType.TYPE_CLASS_NUMBER)
        etPort = portField.second
        serverCard.addView(portField.first, matchParams())
        val keyField = labelledField("API key (optional but recommended)", InputType.TYPE_CLASS_TEXT)
        etApiKey = keyField.second
        serverCard.addView(keyField.first, matchParams(top = 4))
        val keyRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val btnGenKey = actionButton("Generate API key", CARD, TEXT, stroke = true)
        val btnCopyKey = actionButton("Copy API key", CARD, TEXT, stroke = true)
        btnGenKey.setOnClickListener {
            val key = "sk-androidai-" + randomHex(32)
            etApiKey.setText(key)
            savePrefs()
            toast("API key generated. Clients must send it as: Authorization: Bearer <key>")
        }
        btnCopyKey.setOnClickListener { copyToClipboard("AndroidAi API key", etApiKey.text.toString().trim()) }
        keyRow.addView(btnGenKey, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) })
        keyRow.addView(btnCopyKey, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        serverCard.addView(keyRow, matchParams(top = 8))

        serverCard.addView(bodyText("Endpoint (same Wi-Fi, any device):", 12.5f, SECONDARY), matchParams(top = 12))
        tvEndpoint = TextView(this).apply {
            setTextSize(13f)
            typeface = Typeface.MONOSPACE
            setTextColor(col(ACCENT))
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = rounded(INPUT, 12, STROKE)
            setTextIsSelectable(true)
        }
        serverCard.addView(tvEndpoint, matchParams(top = 6))
        val btnCopyEndpoint = actionButton("Copy endpoint URL", CARD, TEXT, stroke = true)
        btnCopyEndpoint.setOnClickListener { copyToClipboard("AndroidAi endpoint", tvEndpoint.text.toString()) }
        serverCard.addView(btnCopyEndpoint, matchParams(top = 8))

        btnToggleServer = actionButton("Start gateway server", ACCENT, DARK_TEXT)
        btnToggleServer.setOnClickListener { toggleServer() }
        serverCard.addView(btnToggleServer, matchParams(top = 10))
        serverCard.addView(
            bodyText(
                "OpenAI clients can use this phone as base_url with the API key above. " +
                    "Keep the phone on Wi-Fi and charging for long jobs. Never port-forward this to the public internet.",
                12f, SECONDARY,
            ),
            matchParams(top = 8),
        )
        spacer(root, 12)

        // In-app chat card
        val chatCard = card(root, "Test chat (inside the app)")
        chatList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        chatScroll = ScrollView(this).apply {
            background = rounded(INPUT, 12, STROKE)
            addView(chatList)
        }
        addChatPlaceholder()
        chatCard.addView(chatScroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(300),
        ).apply { topMargin = dp(4) })
        etChat = EditText(this).apply {
            hint = "Message the loaded model…"
            setHintTextColor(col(SECONDARY))
            setTextColor(col(TEXT))
            setTextSize(15f)
            background = rounded(INPUT, 12, STROKE)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            minLines = 2
            maxLines = 4
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        }
        chatCard.addView(etChat, matchParams(top = 8))
        val chatRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        btnSend = actionButton("Send", ACCENT, DARK_TEXT)
        val btnClear = actionButton("Clear", CARD, TEXT, stroke = true)
        btnSend.setOnClickListener { sendChat() }
        btnClear.setOnClickListener {
            typingRunnable?.let { handler.removeCallbacks(it) }
            typingRunnable = null
            chatList.removeAllViews()
            addChatPlaceholder()
        }
        chatRow.addView(btnSend, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 2f).apply { rightMargin = dp(8) })
        chatRow.addView(btnClear, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        chatCard.addView(chatRow, matchParams(top = 8))
       spacer(root, 12)

        // Log card
        val logCard = card(root, "Log")
        tvLog = TextView(this).apply {
            setTextSize(11f)
            typeface = Typeface.MONOSPACE
            setTextColor(col(SECONDARY))
            setLineSpacing(0f, 1.3f)
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        val logScroll = ScrollView(this).apply {
            background = rounded(INPUT, 12, STROKE)
            addView(tvLog)
        }
        logCard.addView(logScroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(160),
        ).apply { topMargin = dp(4) })
        spacer(root, 14)
        root.addView(bodyText("AndroidAi Gateway v1.3 · 100% on-device · llama.cpp · Gemini Nano · LiteRT-LM · MediaPipe", 11.5f, SECONDARY).apply {
            gravity = Gravity.CENTER
        })

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(col(BG))
            addView(root)
        }
        rootScroll = scroll
        setContentView(scroll)
        animateEntrance(root)

        // Wire up actions that need the widgets to exist.
        spPreset.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                updatePresetInfo()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        btnDownload.setOnClickListener { onDownloadClicked() }
        btnImport.setOnClickListener { pickGgufFile() }
        btnLoad.setOnClickListener { loadSelectedModel() }
        btnUnload.setOnClickListener { unloadModel() }
        etChat.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEND) {
                sendChat()
                true
            } else {
                false
            }
        }
    }

    // ------------------------------------------------------------------
    // Actions
    // ------------------------------------------------------------------

    private fun toggleServer() {
        if (GatewayState.running) {
            stopService(Intent(this, GatewayService::class.java))
            GatewayState.running = false
            toast("Gateway stopped")
            handler.postDelayed({ updateStatusUi() }, 300)
            return
        }
        val portText = etPort.text.toString().trim()
        val port = portText.toIntOrNull()
        if (port == null || port !in 1024..65535) {
            toast("Enter a valid port between 1024 and 65535")
            return
        }
        val apiKey = etApiKey.text.toString().trim()
        savePrefs()
        val intent = GatewayService.startIntent(this, port, apiKey)
        if (Build.VERSION.SDK_INT >= 26) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        handler.postDelayed({ updateStatusUi() }, 400)
    }

    private fun onDownloadClicked() {
        if (downloadInProgress) {
            downloadCancelled = true
            return
        }
        val preset = allPresets.getOrNull(spPreset.selectedItemPosition) ?: return
        downloadInProgress = true
        downloadCancelled = false
        pbDownload.visibility = View.VISIBLE
        pbDownload.progress = 0
        btnDownload.text = "Cancel download"
        tvDownload.text = "Downloading ${preset.displayName}… keep the app open. ${preset.approxSizeMb} MB approx."
        LogBus.log("Downloading ${preset.fileName} (${preset.approxSizeMb} MB approx)")

        executor.execute {
            var lastPostedAt = 0L
            try {
                val file = store.download(
                    preset,
                    onProgress = { done, total ->
                        val now = SystemClock.uptimeMillis()
                        if (now - lastPostedAt > 200) {
                            lastPostedAt = now
                            val pct = if (total > 0) ((done * 100) / total).toInt().coerceIn(0, 100) else 0
                            handler.post {
                                pbDownload.progress = pct
                                tvDownload.text = if (total > 0) {
                                    "Downloading… ${formatBytes(done)} / ${formatBytes(total)} · $pct%"
                                } else {
                                    "Downloading… ${formatBytes(done)}"
                                }
                            }
                        }
                    },
                    isCancelled = { downloadCancelled },
                )
                handler.post {
                    downloadInProgress = false
                    pbDownload.visibility = View.GONE
                    tvDownload.text = "Saved ${file.name} (${formatBytes(file.length())}). Now tap Load model."
                    toast("Model downloaded")
                    switchBackend(backendKindForModelFile(file.name))
                    refreshLocalModels(file.absolutePath)
                    updatePresetInfo()
                }
                LogBus.log("Downloaded ${file.name} (${formatBytes(file.length())})")
            } catch (e: Exception) {
                handler.post {
                    downloadInProgress = false
                    pbDownload.visibility = View.GONE
                    pbDownload.progress = 0
                    tvDownload.text = if (downloadCancelled) {
                        "Download cancelled."
                    } else {
                        "Download failed: ${e.message}"
                    }
                    updatePresetInfo()
                }
                LogBus.log("Download failed: ${e.message}")
            }
        }
    }

    private fun pickGgufFile() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/octet-stream", "*/*"))
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_IMPORT)
        } catch (e: Exception) {
            toast("No file picker available: ${e.message}")
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_IMPORT || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        btnImport.isEnabled = false
        btnImport.text = "Importing…"
        executor.execute {
            try {
                var name = uri.lastPathSegment ?: "model.gguf"
                try {
                    contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                            if (idx >= 0) cursor.getString(idx)?.let { name = it }
                        }
                    }
                } catch (_: Exception) {
                }
                val input = contentResolver.openInputStream(uri)
                    ?: throw IOException("Cannot open the selected file")
                val file = store.importStream(name, input)
                handler.post {
                    btnImport.isEnabled = true
                    btnImport.text = "Import .gguf / .litertlm / .task…"
                    switchBackend(backendKindForModelFile(file.name))
                    refreshLocalModels(file.absolutePath)
                    toast("Imported ${file.name} (${formatBytes(file.length())})")
                }
                LogBus.log("Imported model: ${file.name} (${formatBytes(file.length())})")
            } catch (e: Exception) {
                handler.post {
                    btnImport.isEnabled = true
                    btnImport.text = "Import .gguf / .litertlm / .task…"
                    toast("Import failed: ${e.message}")
                }
                LogBus.log("Import failed: ${e.message}")
            }
        }
    }

    private fun selectedLocalFile(): File? {
        val pos = spLocal.selectedItemPosition
        return localModelFiles.getOrNull(pos)
    }

    private fun loadSelectedModel() {
        if (currentBackend == BackendKind.GEMINI_NANO) {
            loadNanoModel()
            return
        }
        val file = selectedLocalFile()
        if (file == null) {
            toast("No model selected for this backend. Download a preset or import a model file first.")
            return
        }
        val context = etContext.text.toString().trim().toIntOrNull()
        if (context == null || context !in 512..32768) {
            toast("Context size must be between 512 and 32768")
            return
        }
        val threads = etThreads.text.toString().trim().toIntOrNull()
        if (threads == null || threads !in 1..16) {
            toast("Threads must be between 1 and 16")
            return
        }
        savePrefs()
        btnLoad.isEnabled = false
        btnLoad.text = "Loading…"
        val startedAt = SystemClock.uptimeMillis()
        executor.execute {
            try {
                EngineHolder.engine.load(file.absolutePath, context, threads)
                prefs.edit().putString("lastModel", file.absolutePath).apply()
                val seconds = (SystemClock.uptimeMillis() - startedAt) / 1000.0
                handler.post {
                    toast("Model loaded in " + String.format(java.util.Locale.US, "%.1f", seconds) + "s")
                    updateModelInfo()
                    updateStatusUi()
                }
                LogBus.log("Loaded ${file.name} · ctx=$context · threads=$threads · " +
                    String.format(java.util.Locale.US, "%.1fs", seconds))
            } catch (e: Exception) {
                handler.post {
                    toast("Load failed: ${e.message}")
                }
                LogBus.log("Load FAILED (${file.name}): ${e.message}")
            } finally {
                handler.post {
                    btnLoad.isEnabled = true
                    btnLoad.text = loadButtonLabel()
                    updateModelInfo()
                    updateStatusUi()
                }
            }
        }
    }

    private fun unloadModel() {
        executor.execute {
            EngineHolder.engine.unload()
            prefs.edit().remove("lastModel").apply()
            handler.post {
                toast("Model unloaded")
                updateModelInfo()
                updateStatusUi()
            }
            LogBus.log("Model unloaded")
        }
    }

    /**
     * Gemini Nano flow: probe AICore, download Nano via ML Kit when
     * needed (one-time, system-managed inside AICore), then activate
     * the backend through the shared router so the gateway serves it
     * too. Unsupported devices get a clear message and keep working
     * with the file-based backends.
     */
    private fun loadNanoModel() {
        val router = EngineHolder.router
        if (router == null) {
            toast("Engine not initialised yet — reopen the app")
            return
        }
        if (downloadInProgress) {
            toast("A model download is running — let it finish or cancel it first")
            return
        }
        savePrefs()
        btnLoad.isEnabled = false
        btnLoad.text = "Checking Gemini Nano…"
        val startedAt = SystemClock.uptimeMillis()
        executor.execute {
            try {
                val nano = router.nano()
                val st = nano.status()
                var proceed = st == FeatureStatus.AVAILABLE
                if (!proceed && st == FeatureStatus.DOWNLOADABLE) {
                    handler.post {
                        btnLoad.text = "Downloading Nano…"
                        pbDownload.visibility = View.VISIBLE
                        pbDownload.progress = 0
                        tvDownload.text =
                            "Downloading Gemini Nano once (~2–3 GB, inside AICore). " +
                                "Keep the app open and the phone charging."
                    }
                    LogBus.log("Gemini Nano: downloading via AICore…")
                    proceed = nano.downloadNano { downloaded ->
                        val text = "Downloading Gemini Nano… " +
                            "${formatBytes(downloaded)} downloaded (inside AICore)"
                        handler.post { tvDownload.text = text }
                    }
                    handler.post { pbDownload.visibility = View.GONE }
                }
                if (proceed) {
                    val ctx = etContext.text.toString().trim().toIntOrNull() ?: 4096
                    val threads = etThreads.text.toString().trim().toIntOrNull() ?: 4
                    router.load(GEMINI_NANO_MODEL_ID, ctx, threads)
                    prefs.edit().putString("lastModel", GEMINI_NANO_MODEL_ID).apply()
                    val seconds = (SystemClock.uptimeMillis() - startedAt) / 1000.0
                    handler.post {
                        toast(
                            "Gemini Nano loaded in " +
                                String.format(java.util.Locale.US, "%.1f", seconds) + "s"
                        )
                        tvDownload.text = "Gemini Nano is ready."
                        updateModelInfo()
                        updateStatusUi()
                    }
                    LogBus.log(
                        "Loaded Gemini Nano via AICore · " +
                            String.format(java.util.Locale.US, "%.1fs", seconds)
                    )
                } else {
                    val text = nano.statusText()
                    handler.post {
                        toast(
                            "Gemini Nano isn't available on this phone. " +
                                "Switch the AI backend above to llama.cpp or LiteRT-LM.",
                            Toast.LENGTH_LONG,
                        )
                        tvDownload.text = "Gemini Nano status: $text"
                        updateModelInfo()
                    }
                    LogBus.log(
                        "Gemini Nano not ready (status: $text). " +
                            "Use llama.cpp, LiteRT-LM or MediaPipe on this device."
                    )
                }
            } catch (e: Exception) {
                handler.post {
                    toast("Gemini Nano failed: ${e.message}")
                }
                LogBus.log("Gemini Nano load FAILED: ${e.message}")
            } finally {
                try {
                    nanoStatusText = router.nano().statusText()
                } catch (_: Exception) {
                }
                handler.post {
                    btnLoad.isEnabled = true
                    btnLoad.text = loadButtonLabel()
                    updateModelInfo()
                    updateStatusUi()
                }
            }
        }
    }

    /** One-shot AICore probe used by the backend picker and startup. */
    private fun probeNanoStatus() {
        executor.execute {
            try {
                val router = EngineHolder.router ?: return@execute
                val text = router.nano().statusText()
                nanoStatusText = text
                handler.post { updateModelInfo() }
                LogBus.log("Gemini Nano (AICore) status: $text")
            } catch (e: Exception) {
                nanoStatusText = "error: ${e.message}"
                handler.post { updateModelInfo() }
            }
        }
    }

    private fun loadButtonLabel(): String =
        if (currentBackend == BackendKind.GEMINI_NANO) {
            "Check / download Nano model"
        } else {
            "Load model"
        }

    /** Point the load card at [kind]'s model list (refreshes chips + lists). */
    private fun switchBackend(kind: BackendKind) {
        currentBackend = kind
        refreshBackendChips()
        btnLoad.text = loadButtonLabel()
        refreshLocalModels()
    }

    private fun backendChipLabel(kind: BackendKind): String = when (kind) {
        BackendKind.LLAMA -> "llama.cpp"
        BackendKind.GEMINI_NANO -> "Gemini Nano"
        BackendKind.LITERTLM -> "LiteRT-LM"
        BackendKind.MEDIAPIPE -> "MediaPipe"
    }

    /** Repaint the segmented backend chips for [currentBackend]. */
    private fun refreshBackendChips() {
        for ((kind, chip) in backendChips) {
            val selected = kind == currentBackend
            chip.background = rippleBg(if (selected) ACCENT else CARD, 20, STROKE)
            chip.setTextColor(col(if (selected) DARK_TEXT else TEXT))
            chip.typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        }
    }

    private fun onBackendChipClicked(kind: BackendKind) {
        if (kind == currentBackend) {
            refreshBackendChips()
            return
        }
        currentBackend = kind
        refreshBackendChips()
        btnLoad.text = loadButtonLabel()
        refreshLocalModels()
        savePrefs()
        if (kind == BackendKind.GEMINI_NANO) {
            probeNanoStatus()
        }
    }

    // ---------------------------------------------------------------
    // Chat bubbles (PocketPal / MaterialChat style): user messages
    // are accent-filled and right-aligned; assistant replies are
    // surface cards with a typing indicator while streaming, a
    // stats footer, a Copy action, and long-press-to-copy.
    // ---------------------------------------------------------------

    private fun addChatPlaceholder() {
        addChatBubble(
            "AndroidAi",
            "Pick a model above, load it, then talk to it here.\n" +
                "Tip: the same model is reachable from a browser/PC at the endpoint URL.",
            isUser = false,
            note = true,
        )
    }

    private fun addChatBubble(
        label: String,
        text: String,
        isUser: Boolean,
        note: Boolean = false,
    ): Pair<LinearLayout, TextView> {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(2), dp(6), dp(2), dp(6))
        }
        val labelView = TextView(this).apply {
            this.text = label
            setTextSize(11f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(col(if (isUser) ACCENT else SECONDARY))
        }
        val bubble = TextView(this).apply {
            this.text = text
            setTextSize(14.5f)
            setTextColor(col(if (isUser) DARK_TEXT else if (note) SECONDARY else TEXT))
            setLineSpacing(0f, 1.3f)
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = rounded(if (isUser) ACCENT else CARD, 14, if (isUser) null else STROKE)
            if (!isUser) {
                // Long-press an answer to copy just this reply.
                setOnLongClickListener {
                    copyReply(this)
                    true
                }
            }
        }
        container.addView(labelView)
        if (isUser) {
            labelView.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { gravity = Gravity.END }
            container.addView(
                bubble,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    gravity = Gravity.END
                    topMargin = dp(3)
                },
            )
        } else {
            container.addView(
                bubble,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(3) },
            )
        }
        chatList.addView(container)
        container.alpha = 0f
        container.translationY = dp(10).toFloat()
        container.animate().alpha(1f).translationY(0f).setDuration(220).start()
        trimChatHistory()
        return container to bubble
    }

    private fun addAssistantStreamBubble(): Pair<LinearLayout, TextView> {
        val pair = addChatBubble("AndroidAi", "", isUser = false)
        startTypingIndicator(pair.second)
        return pair
    }

    private fun addChatFooter(container: LinearLayout, text: String, ok: Boolean) {
        val footer = TextView(this).apply {
            this.text = text
            setTextSize(11.5f)
            setTextColor(col(if (ok) SECONDARY else DANGER))
            setPadding(dp(2), dp(3), dp(2), 0)
        }
        container.addView(footer)
    }

    private fun addChatCopyButton(container: LinearLayout, bubble: TextView) {
        val btn = TextView(this).apply {
            text = "Copy reply"
            setTextSize(12f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(col(TEXT))
            background = rippleBg(CARD, 16, STROKE)
            setPadding(dp(12), dp(5), dp(12), dp(6))
            isClickable = true
            isFocusable = true
            setOnClickListener { copyReply(bubble) }
        }
        container.addView(
            btn,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(5) },
        )
    }

    private fun copyReply(bubble: TextView) {
        val text = bubble.text.toString()
        if (text.isBlank() || text.startsWith("Thinking")) {
            toast("Nothing to copy yet")
            return
        }
        copyToClipboard("AndroidAi reply", text)
    }

    private fun startTypingIndicator(bubble: TextView) {
        stopTypingIndicator()
        var dots = 0
        val runnable = object : Runnable {
            override fun run() {
                dots = (dots + 1) % 4
                bubble.text = "Thinking" + ".".repeat(dots)
                handler.postDelayed(this, 350)
            }
        }
        typingRunnable = runnable
        handler.post(runnable)
    }

    private fun stopTypingIndicator() {
        typingRunnable?.let { handler.removeCallbacks(it) }
        typingRunnable = null
    }

    private fun trimChatHistory(maxMessages: Int = 40) {
        while (chatList.childCount > maxMessages) {
            chatList.removeViewAt(0)
        }
    }

    private fun sendChat() {
        val message = etChat.text.toString().trim()
        if (message.isEmpty()) return
        if (generating) {
            toast("Please wait for the current reply…")
            return
        }
        val engine = EngineHolder.engine
        if (!engine.isLoaded) {
            toast("Load a model first (section 2)")
            addChatBubble(
                "System",
                "No model is loaded yet — pick a backend and model in section 2 above, " +
                    "tap Load, then send a message here.",
                isUser = false,
                note = true,
            )
            scrollChatToBottom()
            if (::rootScroll.isInitialized && ::loadCardView.isInitialized) {
                rootScroll.smoothScrollTo(0, loadCardView.top)
            }
            return
        }
        generating = true
        btnSend.isEnabled = false
        btnSend.text = "Generating…"
        etChat.text.clear()
        // Keep the screen awake while the model thinks (PocketPal does the same).
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        addChatBubble("You", message, isUser = true)
        val (assistantBox, assistantBubble) = addAssistantStreamBubble()
        scrollChatToBottom()
        savePrefs()
        val temperature = etTemp.text.toString().trim().toFloatOrNull() ?: 0.7f
        val maxTokens = etMaxTokens.text.toString().trim().toIntOrNull() ?: 512
        val params = GenerationParams(
            temperature = temperature.coerceIn(0f, 2f),
            maxTokens = maxTokens.coerceIn(1, 4096),
        )
        val startedAt = SystemClock.uptimeMillis()
        val pieceCount = java.util.concurrent.atomic.AtomicInteger(0)
        executor.execute {
            try {
                val reply = engine.generate(
                    listOf(
                        ChatMessage("system", "You are a helpful assistant. Answer concisely."),
                        ChatMessage("user", message),
                    ),
                    params,
                ) { piece ->
                    pieceCount.incrementAndGet()
                    handler.post {
                        if (typingRunnable != null) {
                            stopTypingIndicator()
                            assistantBubble.text = ""
                        }
                        assistantBubble.append(piece)
                        scrollChatToBottom()
                    }
                }
                val seconds = (SystemClock.uptimeMillis() - startedAt) / 1000.0
                val tokPerSec = if (seconds > 0.05) pieceCount.get() / seconds else 0.0
                handler.post {
                    stopTypingIndicator()
                    if (assistantBubble.text.toString().startsWith("Thinking")) {
                        assistantBubble.text = ""
                    }
                    var footerText = "— done in " +
                        String.format(java.util.Locale.US, "%.1f", seconds) + "s" +
                        " · ~" + reply.length + " chars"
                    if (tokPerSec >= 1.0) {
                        footerText += " · ~" +
                            String.format(java.util.Locale.US, "%.0f", tokPerSec) + " tok/s"
                    }
                    footerText += " —"
                    addChatFooter(assistantBox, footerText, ok = true)
                    addChatCopyButton(assistantBox, assistantBubble)
                    scrollChatToBottom()
                }
                LogBus.log("In-app chat reply: ${reply.length} chars in " +
                    String.format(java.util.Locale.US, "%.1fs", seconds) +
                    " (~" + String.format(java.util.Locale.US, "%.0f", tokPerSec) + " tok/s)")
            } catch (e: Exception) {
                handler.post {
                    stopTypingIndicator()
                    if (assistantBubble.text.toString().startsWith("Thinking")) {
                        assistantBubble.text = ""
                    }
                    addChatFooter(assistantBox, "Error: ${e.message}", ok = false)
                    scrollChatToBottom()
                }
                LogBus.log("In-app chat failed: ${e.message}")
            } finally {
                handler.post {
                    generating = false
                    btnSend.isEnabled = true
                    btnSend.text = "Send"
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    stopTypingIndicator()
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // UI refresh helpers
    // ------------------------------------------------------------------

    private fun refreshLocalModels(preferredPath: String? = null) {
        if (currentBackend == BackendKind.GEMINI_NANO) {
            // Nano has no file: AICore hosts and manages the model.
            localModelFiles = emptyList()
            spLocal.isEnabled = false
            spLocal.adapter = spinnerAdapter(
                listOf("Gemini Nano — served by AICore (no file to load)")
            )
            updateModelInfo()
            return
        }
        spLocal.isEnabled = true
        localModelFiles = store.listModelsForKind(currentBackend)
        val emptyHint = when (currentBackend) {
            BackendKind.LITERTLM -> "(no .litertlm models yet — download or import one)"
            BackendKind.MEDIAPIPE -> "(no .task models yet — download or import one)"
            else -> "(no models yet — download or import one)"
        }
        val names = if (localModelFiles.isEmpty()) {
            listOf(emptyHint)
        } else {
            localModelFiles.map { "${it.name} · ${formatBytes(it.length())}" }
        }
        spLocal.adapter = spinnerAdapter(names)
        if (localModelFiles.isNotEmpty()) {
            val lastPath = preferredPath ?: prefs.getString("lastModel", null)
            var index = localModelFiles.indexOfFirst { it.absolutePath == lastPath }
            if (index < 0 && currentBackend == BackendKind.LLAMA) {
                val profile = AndroidDeviceInfo.profile(this)
                val rec = DeviceRecommender.recommend(profile)
                index = localModelFiles.indexOfFirst { it.name == rec.preset.fileName }
            }
            if (index < 0) index = 0
            spLocal.setSelection(index)
        }
        updateModelInfo()
    }

    private fun updatePresetInfo() {
        if (!::spPreset.isInitialized) return
        val preset = allPresets.getOrNull(spPreset.selectedItemPosition) ?: return
        val downloadedFile = store.fileFor(preset)
        val profile = AndroidDeviceInfo.profile(this)
        val rec = DeviceRecommender.recommend(profile)
        val recommendedMark = if (preset.id == rec.preset.id) "  ★ recommended for this phone" else ""
        tvPresetInfo.text =
            "~${formatBytes(preset.approxSizeMb.toLong() * 1024 * 1024)} · needs ≈${preset.minRamGb} GB RAM$recommendedMark" +
                if (downloadedFile.exists()) {
                    "\nOn this phone: ${formatBytes(downloadedFile.length())}"
                } else {
                    "\nNot downloaded yet"
                }
        if (!downloadInProgress) {
            btnDownload.text = if (downloadedFile.exists()) "Re-download model" else "Download model"
        }
    }

    private fun updateModelInfo() {
        if (!::tvLocalInfo.isInitialized) return
        val engine = EngineHolder.engine
        val router = EngineHolder.router
        // The picker selection drives these lines; the router's active
        // backend is annotated on the Loaded line when it differs.
        val activeKind = router?.activeKind
        val backendLine = when (currentBackend) {
            BackendKind.GEMINI_NANO ->
                "AICore status: " + (nanoStatusText ?: "tap Load to check / download")
            BackendKind.LITERTLM ->
                "LiteRT runtime: ready (Google AI Edge, bundled)"
            BackendKind.MEDIAPIPE ->
                "MediaPipe runtime: ready (bundled, legacy stack)"
            BackendKind.LLAMA ->
                if (router?.llamaNativeAvailable ?: engine.nativeAvailable) {
                    "llama.cpp native engine: ready"
                } else {
                    "llama.cpp native engine: NOT in this build — run scripts/fetch-llama.sh and rebuild"
                }
        }
        val loaded = engine.loadedModelName
        val loadedLine = when {
            loaded == null -> "Loaded model: none"
            activeKind != null && activeKind != currentBackend ->
                "Loaded model: $loaded [via ${activeKind.label}]"
            else -> "Loaded model: $loaded"
        }
        val counts = "GGUF: ${store.listModels().size} · " +
            ".litertlm: ${store.listLitertLmModels().size} · " +
            ".task: ${store.listMediaPipeModels().size}"
        tvLocalInfo.text =
            "Backend: ${currentBackend.label}\n" +
                backendLine + "\n" +
                loadedLine + "\n" +
                "Models on phone: $counts"
    }

    private fun updateStatusUi() {
        if (!::tvStatus.isInitialized) return
        val engine = EngineHolder.engine
        val port = etPort.text.toString().trim().toIntOrNull() ?: GatewayState.port
        val running = GatewayState.running
        val modelText = engine.loadedModelName ?: "no model loaded"
        tvStatus.text =
            (if (running) "● Gateway running" else "○ Gateway stopped") +
                 "  ·  Model: $modelText"
        tvStatus.setTextColor(col(if (running) OK else SECONDARY))
        tvStatus.background = rounded(if (running) OK_BG else CARD, 14, STROKE)

        tvEndpoint.text = NetworkInfo.chatEndpoint(port)

        btnToggleServer.text = if (running) "Stop gateway server" else "Start gateway server"
        btnToggleServer.background = rounded(if (running) DANGER else ACCENT, 14)
        btnToggleServer.setTextColor(col(if (running) DARK_TEXT else DARK_TEXT))
    }

    private fun appendLogLine(line: String) {
        if (!::tvLog.isInitialized) return
        val current = tvLog.text?.toString() ?: ""
        val combined = if (current.isEmpty()) line else current + "\n" + line
        tvLog.text = if (combined.length > 20000) combined.substring(combined.length - 12000) else combined
    }

    private fun scrollChatToBottom() {
        if (::chatScroll.isInitialized) {
            chatScroll.post { chatScroll.fullScroll(View.FOCUS_DOWN) }
        }
    }

    // ------------------------------------------------------------------
    // Small helpers
    // ------------------------------------------------------------------

    private fun savePrefs() {
        if (!::etPort.isInitialized) return
        prefs.edit()
            .putString("backend", currentBackend.name)
            .putString("port", etPort.text.toString().trim())
            .putString("apiKey", etApiKey.text.toString().trim())
            .putString("ctx", etContext.text.toString().trim())
            .putString("threads", etThreads.text.toString().trim())
            .putString("temp", etTemp.text.toString().trim())
            .putString("maxTokens", etMaxTokens.text.toString().trim())
            .apply()
    }

    private fun copyToClipboard(label: String, value: String) {
        if (value.isBlank()) {
            toast("Nothing to copy yet")
            return
        }
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(label, value))
        toast("Copied: $label")
    }

    private fun toast(message: String, length: Int = Toast.LENGTH_SHORT) {
        Toast.makeText(this, message, length).show()
    }

    private fun randomHex(chars: Int): String {
        val bytes = ByteArray((chars + 1) / 2)
        SecureRandom().nextBytes(bytes)
        val hex = bytes.joinToString("") { byte -> String.format(java.util.Locale.US, "%02x", byte) }
        return hex.substring(0, chars)
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun col(hex: String): Int = Color.parseColor(hex)

    private fun rounded(fillHex: String, radiusDp: Int, strokeHex: String? = null): GradientDrawable =
        GradientDrawable().apply {
            cornerRadius = dp(radiusDp).toFloat()
            setColor(col(fillHex))
            if (strokeHex != null) setStroke(dp(1), col(strokeHex))
        }

    /** Rounded background wrapped in a ripple so buttons/chips give
     *  tactile press feedback like Material components. */
    private fun rippleBg(fillHex: String, radiusDp: Int, strokeHex: String? = null): RippleDrawable =
        RippleDrawable(
            ColorStateList.valueOf(Color.argb(48, 255, 255, 255)),
            rounded(fillHex, radiusDp, strokeHex),
            null,
        )

    private fun matchParams(top: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(top) }

    private fun spacer(parent: LinearLayout, heightDp: Int) {
        parent.addView(View(this), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(heightDp),
        ))
    }

    private fun card(parent: LinearLayout, title: String): LinearLayout {
        val view = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(CARD, 16, STROKE)
            setPadding(dp(16), dp(14), dp(16), dp(16))
        }
        val heading = TextView(this).apply {
            text = title
            setTextSize(15f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(col(TEXT))
        }
        view.addView(heading, matchParams(bottomPad()))
        parent.addView(view, matchParams())
        return view
    }

    private fun bottomPad(): Int = 8

    /** Staggered fade/slide-in of the root cards on first display. */
    private fun animateEntrance(root: LinearLayout) {
        root.post {
            for (i in 0 until root.childCount) {
                val child = root.getChildAt(i)
                child.alpha = 0f
                child.translationY = dp(16).toFloat()
                child.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setDuration(340)
                    .setStartDelay((i * 50).toLong())
                    .start()
            }
        }
    }

    private fun bodyText(text: String, sizeSp: Float, colorHex: String): TextView =
        TextView(this).apply {
            this.text = text
            setTextSize(sizeSp)
            setTextColor(col(colorHex))
            setLineSpacing(0f, 1.3f)
        }

    private fun actionButton(
        text: String,
        fillHex: String,
        textHex: String,
        stroke: Boolean = false,
    ): Button = Button(this).apply {
        this.text = text
        setTextSize(15f)
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(col(textHex))
        background = rippleBg(fillHex, 14, if (stroke) STROKE else null)
        setPadding(dp(14), dp(10), dp(14), dp(10))
        isAllCaps = false
    }

    /** Returns (vertical container with label+field, the EditText). */
    private fun labelledField(label: String, inputType: Int): Pair<LinearLayout, EditText> {
        val container = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val caption = TextView(this).apply {
            text = label
            setTextSize(12f)
            setTextColor(col(SECONDARY))
        }
        val field = EditText(this).apply {
            this.inputType = inputType
            setHintTextColor(col(SECONDARY))
            setTextColor(col(TEXT))
            setTextSize(15f)
            background = rounded(INPUT, 12, STROKE)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            if (inputType and InputType.TYPE_CLASS_NUMBER != 0) {
                isSingleLine = true
            }
        }
        container.addView(caption)
        container.addView(field, matchParams(top = 4))
        return container to field
    }

    private fun spinnerAdapter(items: List<String>): ArrayAdapter<String> {
        val hostActivity = this
        return object : ArrayAdapter<String>(hostActivity, android.R.layout.simple_spinner_item, items) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val view = super.getView(position, convertView, parent)
                (view as? TextView)?.apply {
                    setTextColor(col(TEXT))
                    setTextSize(15f)
                    setPadding(dp(10), dp(10), dp(10), dp(10))
                }
                return view
            }

            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
                val view = super.getDropDownView(position, convertView, parent)
                view.setBackgroundColor(col(CARD))
                (view as? TextView)?.apply {
                    setTextColor(col(TEXT))
                    setTextSize(15f)
                    setPadding(dp(14), dp(12), dp(14), dp(12))
                }
                return view
            }
        }
    }

    private fun styledSpinner(items: List<String>): Spinner {
        return Spinner(this).apply {
            adapter = spinnerAdapter(items)
            background = rounded(INPUT, 12, STROKE)
            setPadding(dp(6), 0, dp(6), 0)
            setPopupBackgroundDrawable(rounded(CARD, 12, STROKE))
        }
    }

    private companion object {
        const val BG = "#0F1115"
        const val CARD = "#1A1E26"
        const val INPUT = "#12151C"
        const val STROKE = "#262C3A"
        const val ACCENT = "#8B7CFF"
        const val TEXT = "#F2F4F8"
        const val SECONDARY = "#9AA3B2"
        const val DARK_TEXT = "#14171D"
        const val OK = "#3DD68C"
        const val OK_BG = "#122A1E"
        const val DANGER = "#FF5C6C"

        const val REQ_IMPORT = 1001
        const val REQ_NOTIF = 7
    }
}
