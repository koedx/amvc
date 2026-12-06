package app.softfog.amvc.bench

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.softfog.amvc.AmvcWork
import app.softfog.amvc.AppInfo
import app.softfog.amvc.engine.bench.BenchConfig
import app.softfog.amvc.engine.bench.BenchMode
import app.softfog.amvc.engine.bench.BenchPlan
import app.softfog.amvc.engine.bench.PlanException
import app.softfog.amvc.engine.bench.BenchProgress
import app.softfog.amvc.engine.bench.DecodeBench
import app.softfog.amvc.engine.geom.OutputProfile
import app.softfog.amvc.engine.media.AudioTrackChooser
import app.softfog.amvc.engine.media.DecoderDecision
import app.softfog.amvc.engine.media.DeviceDecoders
import app.softfog.amvc.engine.media.MediaProbe
import app.softfog.amvc.engine.media.ProbedStream
import app.softfog.amvc.engine.media.SourceInfo
import app.softfog.amvc.engine.media.SourceProbe
import app.softfog.amvc.engine.media.VideoTrackInfo
import app.softfog.amvc.engine.storage.StorageCheck
import app.softfog.core.SoftFog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Time limits offered on the screen; null runs the whole file. */
val TIME_LIMITS: List<Long?> = listOf(30_000L, 60_000L, 120_000L, null)

/** One decoder the bench offers: a MediaCodec decoder by name, or FFmpeg software ([name] null). */
data class DecoderOption(val name: String?, val label: String, val isHardware: Boolean)

data class BenchUiState(
    val uri: Uri? = null,
    val source: SourceInfo? = null,
    /** MediaExtractor's view of the video, for the GPU and CPU copy modes; null when it cannot read the file. */
    val extractorTrack: VideoTrackInfo? = null,
    val decoders: List<DecoderOption> = emptyList(),
    /** Index into [decoders]. */
    val decoderIndex: Int = -1,
    val rule: DecoderDecision? = null,
    val audioStreams: List<ProbedStream> = emptyList(),
    val audioChoice: AudioTrackChooser.Choice? = null,
    val audioIndex: Int? = null,
    val mode: BenchMode = BenchMode.NATIVE,
    val profile: OutputProfile = OutputProfile.NATIVE,
    val timeLimitMs: Long? = 60_000L,
    val probing: Boolean = false,
    val running: Boolean = false,
    val progress: BenchProgress? = null,
    val reports: List<String> = emptyList(),
    val error: String? = null,
    val storageChecking: Boolean = false,
    // ---- Bench plans (D-061)
    /** Plans shipped in the APK (assets/bench-plans), by name without ".json". */
    val builtInPlans: List<String> = emptyList(),
    val plan: BenchPlan? = null,
    /** Where the plan came from: "built-in step5", "imported x.json", "pasted". */
    val planSource: String? = null,
    val planError: String? = null,
    val clipsFolder: Uri? = null,
    val planRunning: Boolean = false,
    val planStatus: PlanStatus? = null,
    /** The latest results JSON, kept for Copy. */
    val planJson: String? = null,
    val planResultsFile: String? = null,
    val planWriteError: String? = null,
    /** An in-app update is being installed: no new runs (D-065). */
    val updating: Boolean = false,
) {
    /** Anything running that the controls must not disturb. */
    val busy: Boolean get() = running || planRunning || storageChecking

    val clipsFolderLabel: String?
        get() = clipsFolder?.let { runCatching { DocumentsContract.getTreeDocumentId(it) }.getOrNull() ?: it.toString() }

    val canRunPlan: Boolean get() = !busy && !updating && plan != null && clipsFolder != null

    val video: ProbedStream? get() = source?.video
    val selectedDecoder: DecoderOption? get() = decoders.getOrNull(decoderIndex)
    val selectedAudio: ProbedStream? get() = audioStreams.firstOrNull { it.index == audioIndex }

    /** Why the current settings cannot run, or null. */
    val blocker: String?
        get() = when {
            source == null -> "Choose a video first."
            mode == BenchMode.AUDIO -> if (selectedAudio == null) "This file has no audio track." else null
            video == null -> "This file has no video track."
            video!!.unsupportedReason != null -> video!!.unsupportedReason
            mode == BenchMode.GPU || mode == BenchMode.CPU_COPY -> when {
                extractorTrack == null -> "Android's extractor cannot read this file; use Native."
                selectedDecoder?.name == null -> "${mode.label} needs a MediaCodec decoder."
                else -> null
            }
            else -> null
        }

    val canRun: Boolean get() = !busy && !updating && !probing && blocker == null
}

class BenchViewModel(app: Application) : AndroidViewModel(app) {
    private val bench = DecodeBench(app)
    private val planRunner = PlanRunner(app, bench)
    private val prefs = app.getSharedPreferences("bench", Context.MODE_PRIVATE)
    private val _state = MutableStateFlow(BenchUiState(
        builtInPlans = runCatching { app.assets.list(PLAN_ASSETS)!!.filter { it.endsWith(".json") }.map { it.removeSuffix(".json") }.sorted() }
            .getOrDefault(emptyList()),
        clipsFolder = prefs.getString(KEY_CLIPS_FOLDER, null)?.let(Uri::parse)?.takeIf { uri ->
            app.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }
        },
    ))
    val state: StateFlow<BenchUiState> = _state.asStateFlow()

    init {
        // The busy rule (D-065): the updater won't install during a run, and no run starts during an install.
        viewModelScope.launch {
            _state.map { it.running || it.planRunning }.distinctUntilChanged().collect { AmvcWork.benchRunning.value = it }
        }
        viewModelScope.launch {
            SoftFog.updater.active.collect { active -> _state.update { it.copy(updating = active) } }
        }
    }

    // ---- Bench plans (D-061) ------------------------------------------------------------------

    fun loadBuiltInPlan(name: String) = loadPlan("built-in $name") {
        getApplication<Application>().assets.open("$PLAN_ASSETS/$name.json").bufferedReader().use { it.readText() }
    }

    fun importPlan(uri: Uri) = loadPlan("imported ${uri.lastPathSegment?.substringAfterLast('/') ?: "file"}") {
        val resolver = getApplication<Application>().contentResolver
        resolver.openInputStream(uri)!!.use { input ->
            // InputStream.readNBytes needs API 33; read with a cap by hand.
            val buf = java.io.ByteArrayOutputStream()
            val chunk = ByteArray(8192)
            while (true) {
                val n = input.read(chunk)
                if (n < 0) break
                buf.write(chunk, 0, n)
                if (buf.size() > MAX_PLAN_BYTES) throw PlanException("file is over ${MAX_PLAN_BYTES / 1024} KiB")
            }
            buf.toString(Charsets.UTF_8.name())
        }
    }

    fun pastePlan(text: String) = loadPlan("pasted") { text }

    private fun loadPlan(source: String, read: () -> String) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { BenchPlan.parse(read()) } }
            result.onSuccess { p -> _state.update { it.copy(plan = p, planSource = source, planError = null) } }
                .onFailure { e -> _state.update { it.copy(planError = "Plan not loaded ($source): ${e.message}") } }
        }
    }

    /** The clips folder, kept across restarts with a persisted grant. */
    fun pickClipsFolder(tree: Uri) {
        val resolver = getApplication<Application>().contentResolver
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val kept = runCatching { resolver.takePersistableUriPermission(tree, flags) }
            .recoverCatching { resolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            .isSuccess
        _state.value.clipsFolder?.takeIf { it != tree }?.let { old ->
            runCatching { resolver.releasePersistableUriPermission(old, flags) }
        }
        if (kept) prefs.edit { putString(KEY_CLIPS_FOLDER, tree.toString()) }
        _state.update {
            it.copy(clipsFolder = tree, planError = if (kept) null else "This folder's access will not survive a restart.")
        }
    }

    fun runPlan() {
        val s = _state.value
        val plan = s.plan ?: return
        val tree = s.clipsFolder ?: return
        if (!s.canRunPlan) return
        _state.update {
            it.copy(planRunning = true, planStatus = null, planJson = null, planResultsFile = null, planWriteError = null,
                planError = null, progress = null)
        }
        viewModelScope.launch {
            val outcome = runCatching {
                planRunner.run(
                    this, plan, tree,
                    onStatus = { st -> _state.update { it.copy(planStatus = st) } },
                    onProgress = { p -> _state.update { it.copy(progress = p) } },
                    onResults = { json -> _state.update { it.copy(planJson = json) } },
                )
            }
            _state.update { st ->
                outcome.fold(
                    onSuccess = { o ->
                        st.copy(planRunning = false, planStatus = null, progress = null, planJson = o.json,
                            planResultsFile = o.resultsUri?.let { u -> runCatching { DocumentsContract.getDocumentId(u) }.getOrNull() },
                            planWriteError = o.writeError)
                    },
                    onFailure = { e ->
                        st.copy(planRunning = false, planStatus = null, progress = null,
                            planError = "Plan failed: ${e.message ?: e::class.simpleName}")
                    },
                )
            }
        }
    }

    fun stopPlan() = planRunner.requestStop()

    /** Where the video picker opens: the folder of the last video picked (D-059). */
    val videoPickerStart: Uri? get() = prefs.getString(KEY_VIDEO_FOLDER, null)?.let(Uri::parse)

    /** Where the folder picker opens: the last folder checked. */
    val folderPickerStart: Uri? get() = prefs.getString(KEY_STORAGE_FOLDER, null)?.let(Uri::parse)

    fun pickSource(uri: Uri) {
        prefs.edit { putString(KEY_VIDEO_FOLDER, (containingFolder(uri) ?: uri).toString()) }
        _state.update {
            it.copy(uri = uri, source = null, extractorTrack = null, decoders = emptyList(), decoderIndex = -1, rule = null,
                audioStreams = emptyList(), audioChoice = null, audioIndex = null, probing = true, error = null)
        }
        viewModelScope.launch {
            val app = getApplication<Application>()
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val source = SourceProbe.probe(app, uri)
                    val extractor = runCatching { MediaProbe.probe(app, uri) }.getOrNull()
                    val video = source.video
                    val options = video?.let { DeviceDecoders.optionsFor(it) } ?: emptyList()
                    val rule = video?.let { DeviceDecoders.decide(source, it, options) }
                    Probed(source, extractor, options.map {
                        DecoderOption(it.name, it.name + (if (it.isHardware) " · hardware" else " · Android software") +
                            (if (!it.covers) " · may not support this file" else ""), it.isHardware)
                    }, rule)
                }
            }
            result.onSuccess { p ->
                val software = DecoderOption(null, "FFmpeg software · ${Runtime.getRuntime().availableProcessors()} threads", false)
                val decoders = p.decoders + software
                val ruleIndex = decoders.indexOfFirst { it.name == p.rule?.hardware }.takeIf { it >= 0 } ?: decoders.lastIndex
                val choice = AudioTrackChooser.choose(p.source.streams)
                _state.update { s ->
                    s.copy(
                        source = p.source,
                        extractorTrack = p.extractor,
                        decoders = decoders,
                        decoderIndex = ruleIndex,
                        rule = p.rule,
                        audioStreams = p.source.audio,
                        audioChoice = choice,
                        audioIndex = choice.stream?.index,
                        probing = false,
                        error = p.source.video?.unsupportedReason,
                    )
                }
            }.onFailure { e ->
                _state.update { it.copy(probing = false, error = "Could not read the file: ${e.message}") }
            }
        }
    }

    private data class Probed(
        val source: SourceInfo, val extractor: VideoTrackInfo?, val decoders: List<DecoderOption>, val rule: DecoderDecision?,
    )

    fun selectDecoder(index: Int) = _state.update { it.copy(decoderIndex = index) }
    fun selectAudio(index: Int) = _state.update { it.copy(audioIndex = index) }
    fun selectMode(mode: BenchMode) = _state.update { it.copy(mode = mode) }
    fun selectProfile(profile: OutputProfile) = _state.update { it.copy(profile = profile) }
    fun selectTimeLimit(ms: Long?) = _state.update { it.copy(timeLimitMs = ms) }
    fun clearReports() = _state.update { it.copy(reports = emptyList()) }

    fun run() {
        val s = _state.value
        val source = s.source ?: return
        val uri = s.uri ?: return
        if (!s.canRun) return
        val decoder = s.selectedDecoder
        val ruleText = s.rule?.let { r ->
            val followed = decoder?.name == r.hardware
            r.reason + if (followed) "" else " · overridden by the bench's choice"
        }
        val audioReason = s.audioChoice?.takeIf { it.stream?.index == s.audioIndex }?.reason ?: "picked on the bench"
        _state.update { it.copy(running = true, progress = null, error = null) }
        viewModelScope.launch {
            val result = bench.run(
                BenchConfig(uri, source, source.video, s.extractorTrack, decoder?.name, ruleText,
                    s.selectedAudio, audioReason, s.mode, s.profile, s.timeLimitMs),
            ) { p -> _state.update { it.copy(progress = p) } }
            val report = result.report(AppInfo.APP_VERSION, AppInfo.REVISION_DATE)
            _state.update { it.copy(running = false, reports = listOf(report) + it.reports) }
        }
    }

    fun stop() = bench.requestStop()

    /**
     * Storage check (StorageCheck) in a folder picked with the system picker: creates a
     * temporary file there, runs the check, deletes the file, and adds the report.
     */
    fun checkStorage(tree: Uri) {
        prefs.edit { putString(KEY_STORAGE_FOLDER, tree.toString()) }
        _state.update { it.copy(storageChecking = true, error = null) }
        viewModelScope.launch {
            val lines = withContext(Dispatchers.IO) {
                val resolver = getApplication<Application>().contentResolver
                val folderId = DocumentsContract.getTreeDocumentId(tree)
                val folder = DocumentsContract.buildDocumentUriUsingTree(tree, folderId)
                var file: Uri? = null
                runCatching {
                    file = DocumentsContract.createDocument(resolver, folder, "application/octet-stream", "amvc-storage-check.tmp")
                        ?: error("could not create a file in $folderId")
                    resolver.openFileDescriptor(file!!, "rw")!!.use { StorageCheck.run(it, folderId) }
                }.getOrElse { e -> listOf("Storage check: $folderId", "Failed: ${e.message ?: e::class.simpleName}") }
                    .let { lines ->
                        val deleted = file?.let { runCatching { DocumentsContract.deleteDocument(resolver, it) }.getOrDefault(false) }
                        if (deleted == false) lines + "Could not delete amvc-storage-check.tmp; delete it by hand" else lines
                    }
            }
            val report = (listOf("amvc ${AppInfo.APP_VERSION} (${AppInfo.REVISION_DATE})") + lines).joinToString("\n")
            _state.update { it.copy(storageChecking = false, reports = listOf(report) + it.reports) }
        }
    }

    override fun onCleared() {
        planRunner.requestStop()
        bench.requestStop()
    }

    private companion object {
        const val KEY_VIDEO_FOLDER = "video_picker_start"
        const val KEY_STORAGE_FOLDER = "storage_picker_start"
        const val KEY_CLIPS_FOLDER = "plan_clips_folder"
        const val PLAN_ASSETS = "bench-plans"
        const val MAX_PLAN_BYTES = 256 * 1024
        const val EXTERNAL_STORAGE = "com.android.externalstorage.documents"

        /**
         * The folder holding a picked document, where the provider's document ids are paths
         * (Android's external storage provider: "primary:Movies/clip.mkv"); null elsewhere, and
         * the picker is then pointed at the document itself.
         */
        fun containingFolder(doc: Uri): Uri? {
            if (doc.authority != EXTERNAL_STORAGE) return null
            val id = runCatching { DocumentsContract.getDocumentId(doc) }.getOrNull() ?: return null
            val colon = id.indexOf(':')
            if (colon < 0) return null
            val path = id.substring(colon + 1)
            val parent = id.substring(0, colon + 1) + path.substringBeforeLast('/', "")
            return DocumentsContract.buildDocumentUri(EXTERNAL_STORAGE, parent)
        }
    }
}
