package app.softfog.amvc.bench

import android.app.Application
import android.net.Uri
import android.provider.DocumentsContract
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.softfog.amvc.AppInfo
import app.softfog.amvc.engine.bench.BenchConfig
import app.softfog.amvc.engine.bench.BenchMode
import app.softfog.amvc.engine.bench.BenchProgress
import app.softfog.amvc.engine.bench.DecodeBench
import app.softfog.amvc.engine.geom.OutputProfile
import app.softfog.amvc.engine.media.DecoderInfo
import app.softfog.amvc.engine.media.MediaProbe
import app.softfog.amvc.engine.media.VideoTrackInfo
import app.softfog.amvc.engine.storage.StorageCheck
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Time limits offered on the screen; null runs the whole file. */
val TIME_LIMITS: List<Long?> = listOf(30_000L, 60_000L, 120_000L, null)

data class BenchUiState(
    val uri: Uri? = null,
    val track: VideoTrackInfo? = null,
    val decoders: List<DecoderInfo> = emptyList(),
    val decoderName: String? = null,
    val mode: BenchMode = BenchMode.NATIVE,
    val profile: OutputProfile = OutputProfile.NATIVE,
    val timeLimitMs: Long? = 60_000L,
    val probing: Boolean = false,
    val running: Boolean = false,
    val progress: BenchProgress? = null,
    val reports: List<String> = emptyList(),
    val error: String? = null,
    val storageChecking: Boolean = false,
) {
    val selectedDecoder: DecoderInfo? get() = decoders.firstOrNull { it.name == decoderName }
    val canRun: Boolean get() = track != null && decoderName != null && !running && !probing
}

class BenchViewModel(app: Application) : AndroidViewModel(app) {
    private val bench = DecodeBench(app)
    private val _state = MutableStateFlow(BenchUiState())
    val state: StateFlow<BenchUiState> = _state.asStateFlow()

    fun pickSource(uri: Uri) {
        _state.update { it.copy(uri = uri, track = null, decoders = emptyList(), decoderName = null, probing = true, error = null) }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val track = MediaProbe.probe(getApplication(), uri)
                    track to MediaProbe.decodersFor(track)
                }
            }
            result.onSuccess { (track, decoders) ->
                _state.update { s ->
                    s.copy(
                        track = track,
                        decoders = decoders,
                        decoderName = decoders.firstOrNull { it.supportsTrack }?.name ?: decoders.firstOrNull()?.name,
                        probing = false,
                        error = if (decoders.isEmpty()) "No decoder on this device for ${track.mime}" else null,
                    )
                }
            }.onFailure { e ->
                _state.update { it.copy(probing = false, error = "Could not read the file: ${e.message}") }
            }
        }
    }

    fun selectDecoder(name: String) = _state.update { it.copy(decoderName = name) }
    fun selectMode(mode: BenchMode) = _state.update { it.copy(mode = mode) }
    fun selectProfile(profile: OutputProfile) = _state.update { it.copy(profile = profile) }
    fun selectTimeLimit(ms: Long?) = _state.update { it.copy(timeLimitMs = ms) }
    fun clearReports() = _state.update { it.copy(reports = emptyList()) }

    fun run() {
        val s = _state.value
        val track = s.track ?: return
        val decoder = s.selectedDecoder ?: return
        val uri = s.uri ?: return
        _state.update { it.copy(running = true, progress = null, error = null) }
        viewModelScope.launch {
            val result = bench.run(
                BenchConfig(uri, track, decoder.name, decoder.isHardware, s.mode, s.profile, s.timeLimitMs),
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
        bench.requestStop()
    }
}
