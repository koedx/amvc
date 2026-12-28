package app.softfog.amvc.convert

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.os.StatFs
import android.provider.DocumentsContract
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.softfog.amvc.data.AmvcDatabase
import app.softfog.amvc.data.ItemEntity
import app.softfog.amvc.data.ItemState
import app.softfog.amvc.data.JobEntity
import app.softfog.amvc.engine.geom.OutputProfile
import app.softfog.amvc.engine.job.DamagePolicy
import app.softfog.amvc.engine.job.Preflight
import app.softfog.amvc.engine.job.PreflightReport
import app.softfog.amvc.engine.job.SourceFingerprint
import app.softfog.amvc.engine.job.StopReason
import app.softfog.amvc.engine.media.DecoderDecision
import app.softfog.amvc.engine.media.DeviceDecoders
import app.softfog.amvc.engine.media.ProbedStream
import app.softfog.amvc.engine.media.SourceInfo
import app.softfog.amvc.engine.media.SourceProbe
import app.softfog.amvc.engine.storage.FdIo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant

data class ConvertUiState(
    val sourceUri: Uri? = null,
    val source: SourceInfo? = null,
    val probing: Boolean = false,
    val outputTree: Uri? = null,
    val outputLabel: String? = null,
    val damagePolicy: DamagePolicy = DamagePolicy.CONVERT_READABLE,
    /** The preflight sheet, open while non-null. */
    val preflight: PreflightReport? = null,
    val decision: DecoderDecision? = null,
    val audioAnswer: ProbedStream? = null,
    val conflictAnswer: String = "NUMBER",
    val freeKnown: Boolean = true,
    val checking: Boolean = false,
    /** The item shown (the newest), and the running one's progress. */
    val item: ItemEntity? = null,
    val live: LiveProgress? = null,
    val error: String? = null,
) {
    val canStart: Boolean get() = source != null && outputTree != null && !checking && item?.itemState?.let { it.finished || it == ItemState.NEEDS_ATTENTION } != false
}

/** The Convert tab (spec/07-ui.md, Convert tab): one source, one output folder, one item at a time. */
class ConvertViewModel(app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("convert", Context.MODE_PRIVATE)
    private val dao = AmvcDatabase.get(app).dao()
    private val profile = OutputProfile.NATIVE
    private val _state = MutableStateFlow(ConvertUiState())
    val state: StateFlow<ConvertUiState> = _state

    /** Where the video picker opens: the folder of the last source picked (D-059). */
    val sourcePickerStart: Uri? get() = prefs.getString(KEY_SOURCE_FOLDER, null)?.let(Uri::parse)
    val outputPickerStart: Uri? get() = _state.value.outputTree ?: prefs.getString(KEY_OUTPUT, null)?.let(Uri::parse)

    init {
        prefs.getString(KEY_OUTPUT, null)?.let(Uri::parse)?.let { tree ->
            if (app.contentResolver.persistedUriPermissions.any { it.uri == tree && it.isWritePermission }) {
                _state.update { it.copy(outputTree = tree, outputLabel = label(tree)) }
            }
        }
        viewModelScope.launch { ConvertController.changes.collect { reload() } }
        viewModelScope.launch { ConvertController.live.collect { p -> _state.update { it.copy(live = p) } } }
    }

    private suspend fun reload() {
        val item = withContext(Dispatchers.IO) { dao.latestItem() }
        _state.update { it.copy(item = item) }
    }

    fun pickSource(uri: Uri) {
        val app = getApplication<Application>()
        runCatching { app.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        prefs.edit { putString(KEY_SOURCE_FOLDER, (containingFolder(uri) ?: uri).toString()) }
        _state.update { it.copy(sourceUri = uri, source = null, probing = true, error = null) }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { SourceProbe.probe(app, uri) } }
            _state.update {
                it.copy(probing = false, source = result.getOrNull(),
                    error = result.exceptionOrNull()?.let { e -> "Cannot open this file: ${e.message}" })
            }
        }
    }

    fun pickOutput(tree: Uri) {
        val app = getApplication<Application>()
        runCatching {
            app.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
        prefs.edit { putString(KEY_OUTPUT, tree.toString()) }
        _state.update { it.copy(outputTree = tree, outputLabel = label(tree)) }
    }

    fun setDamagePolicy(p: DamagePolicy) = _state.update { it.copy(damagePolicy = p) }

    /** Start: the preflight (spec/06-batch-naming.md); the job starts only from its sheet. */
    fun checkBeforeStart() {
        val s = _state.value
        val source = s.source ?: return
        val tree = s.outputTree ?: return
        val app = getApplication<Application>()
        _state.update { it.copy(checking = true, error = null) }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val free = freeBytes(app, tree)
                    val exists = SafFiles.outputName(source.displayName) in SafFiles.names(app.contentResolver, tree)
                    val report = Preflight.check(source, profile, LANGUAGE, exists, if (free < 0) Long.MAX_VALUE else free)
                    val decision = source.video?.let { DeviceDecoders.decide(source, it) }
                    Triple(report, decision, free >= 0)
                }
            }
            result.fold(
                onSuccess = { (report, decision, known) ->
                    _state.update {
                        it.copy(checking = false, preflight = report, decision = decision, freeKnown = known,
                            audioAnswer = report.audio.stream, conflictAnswer = "NUMBER")
                    }
                },
                onFailure = { e -> _state.update { it.copy(checking = false, error = "Check failed: ${e.message}") } },
            )
        }
    }

    fun answerAudio(stream: ProbedStream) = _state.update { it.copy(audioAnswer = stream) }
    fun answerConflict(policy: String) = _state.update { it.copy(conflictAnswer = policy) }
    fun dismissPreflight() = _state.update { it.copy(preflight = null) }

    /** Creates the job and its item from the sheet's answers and starts the worker. */
    fun start() {
        val s = _state.value
        val source = s.source ?: return
        val uri = s.sourceUri ?: return
        val tree = s.outputTree ?: return
        val report = s.preflight ?: return
        if (!report.canStart) return
        val app = getApplication<Application>()
        _state.update { it.copy(preflight = null, checking = true) }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val (size, modified) = SafFiles.sizeAndModified(app.contentResolver, uri)
                    val fp = app.contentResolver.openFileDescriptor(uri, "r")!!.use { SourceFingerprint.of(size, modified, FdIo(it.fileDescriptor)) }
                    val jobId = dao.insertJob(JobEntity(
                        createdUtc = Instant.now().toString(), profileId = profile.id, outputTreeUri = tree.toString(),
                        damagePolicy = s.damagePolicy.name, audioLanguage = LANGUAGE,
                        conflictPolicy = if (report.outputExists) s.conflictAnswer else "NUMBER",
                        namingTemplate = "[AMV] %(filename)s.%(ext)s",
                    ))
                    val audio = s.audioAnswer
                    val audioReason = when {
                        audio == null -> "no audio track"
                        report.audioNeedsAnswer -> "review answer"
                        else -> report.audio.reason
                    }
                    dao.insertItem(ItemEntity(
                        jobId = jobId, sourceUri = uri.toString(), sourceName = source.displayName, durationUs = source.durationUs,
                        fpSize = fp.size, fpModifiedMs = fp.modifiedMs, fpHead = fp.headSha256, fpTail = fp.tailSha256,
                        audioStream = audio?.index, audioReason = audioReason,
                        decoder = s.decision?.hardware, decoderReason = s.decision?.reason ?: "software",
                        outputName = SafFiles.outputName(source.displayName), partUri = null, outputUri = null,
                        state = ItemState.QUEUED.name, reason = null, checkpoint = null, startedUtc = null, finishedUtc = null,
                    ))
                }
            }
            result.fold(
                onSuccess = { id -> ConvertController.start(app, id); ConvertController.changed() },
                onFailure = { e -> _state.update { it.copy(error = "Could not start: ${e.message}") } },
            )
            _state.update { it.copy(checking = false) }
        }
    }

    fun pause() = stop(StopReason.PAUSE)
    fun cancel() = stop(StopReason.CANCEL)

    private fun stop(reason: StopReason) {
        val id = _state.value.item?.id ?: return
        viewModelScope.launch(Dispatchers.IO) { ConvertController.stop(getApplication(), id, reason) }
    }

    /** Continues from the last checkpoint, a failed item too: its attempts count from nothing again. */
    fun resume() {
        val id = _state.value.item?.id ?: return
        viewModelScope.launch(Dispatchers.IO) {
            if (ConvertController.running.value == id) return@launch
            val item = dao.item(id)?.takeIf { it.itemState.resumable || it.itemState == ItemState.FAILED } ?: return@launch
            dao.updateItem(item.copy(state = ItemState.QUEUED.name, reason = null))
            ConvertController.changed()
            ConvertController.start(getApplication(), id)
        }
    }

    /** Deletes a cancelled or failed item's `.part` file and forgets the item. */
    fun discard() = forget(deletePart = true)

    /** Needs attention: start the item again from nothing (a new fingerprint and preflight). */
    fun restart() {
        val source = _state.value.item?.sourceUri?.let(Uri::parse)
        forget(deletePart = true)
        // After the app was closed the source has to be opened again; Start then checks it.
        if (_state.value.source != null && _state.value.sourceUri == source) checkBeforeStart() else source?.let(::pickSource)
    }

    /** Needs attention: leave the item; its partial output is deleted. */
    fun skip() = forget(deletePart = true)

    /** Hides a finished item. */
    fun dismiss() = forget(deletePart = false)

    private fun forget(deletePart: Boolean) {
        val item = _state.value.item ?: return
        val app = getApplication<Application>()
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                if (deletePart) item.partUri?.let { runCatching { DocumentsContract.deleteDocument(app.contentResolver, Uri.parse(it)) } }
                dao.deleteJob(item.jobId)
            }
            ConvertController.changed()
        }
    }

    private fun label(tree: Uri): String =
        runCatching { DocumentsContract.getTreeDocumentId(tree).substringAfter(':').ifEmpty { "storage root" } }.getOrDefault(tree.toString())

    companion object {
        private const val KEY_SOURCE_FOLDER = "source_picker_start"
        private const val KEY_OUTPUT = "output_tree"
        private const val LANGUAGE = "eng"
        private const val EXTERNAL_STORAGE = "com.android.externalstorage.documents"

        /**
         * Free bytes on the output folder's volume: through the path for Android's external
         * storage provider, else the provider's root; -1 when unknown (the job checks at every
         * checkpoint anyway).
         */
        fun freeBytes(context: Context, tree: Uri): Long = runCatching {
            val docId = DocumentsContract.getTreeDocumentId(tree)
            if (tree.authority == EXTERNAL_STORAGE) {
                val volume = docId.substringBefore(':')
                val dir = if (volume == "primary") Environment.getExternalStorageDirectory() else File("/storage/$volume")
                return@runCatching StatFs(dir.path).availableBytes
            }
            val roots = DocumentsContract.buildRootsUri(tree.authority)
            context.contentResolver.query(roots, arrayOf(DocumentsContract.Root.COLUMN_DOCUMENT_ID, DocumentsContract.Root.COLUMN_AVAILABLE_BYTES), null, null, null)?.use { c ->
                var only = -1L
                var count = 0
                while (c.moveToNext()) {
                    count++
                    val rootDoc = c.getString(0) ?: continue
                    val avail = if (c.isNull(1)) -1L else c.getLong(1)
                    if (docId == rootDoc || docId.startsWith("$rootDoc/")) return@runCatching avail
                    only = avail
                }
                if (count == 1) only else -1L
            } ?: -1L
        }.getOrDefault(-1L)

        private fun containingFolder(doc: Uri): Uri? {
            if (doc.authority != EXTERNAL_STORAGE) return null
            val id = runCatching { DocumentsContract.getDocumentId(doc) }.getOrNull() ?: return null
            val colon = id.indexOf(':')
            if (colon < 0) return null
            val path = id.substring(colon + 1)
            return DocumentsContract.buildDocumentUri(EXTERNAL_STORAGE, id.substring(0, colon + 1) + path.substringBeforeLast('/', ""))
        }
    }
}
