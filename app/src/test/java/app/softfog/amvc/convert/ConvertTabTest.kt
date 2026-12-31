package app.softfog.amvc.convert

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.IntentFilter
import android.content.pm.ProviderInfo
import android.provider.DocumentsContract
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import androidx.work.workDataOf
import app.softfog.amvc.AmvcBusyHook
import app.softfog.amvc.data.AmvcDatabase
import app.softfog.amvc.data.ItemState
import app.softfog.amvc.engine.amv.AmvParams
import app.softfog.amvc.engine.amv.AmvReader
import app.softfog.amvc.engine.bench.AmvVerify
import app.softfog.amvc.engine.job.StopReason
import app.softfog.amvc.engine.storage.ChannelIo
import app.softfog.core.update.Readiness
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowLog
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/**
 * The Convert tab in a simulated Android 10, from its view model through the worker, database,
 * notification and native library to the finished file (spec/04-engine.md, Checks). Skipped
 * without AMVC_HOST_LIB, the output folder of engine/src/test/native/build-host-lib.sh.
 *
 * Not simulated: hardware decoders, Android's job scheduling and process death.
 */
@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.INSTRUMENTATION_TEST)   // the test runs off the main thread, as the app's work does
@Config(sdk = [29], application = Application::class, shadows = [RealFileOs::class])
class ConvertTabTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val dao get() = AmvcDatabase.get(app).dao()
    private val notes get() = shadowOf(app.getSystemService(NotificationManager::class.java))
    private val folder get() = FolderProvider.root
    private lateinit var source: File
    private lateinit var vm: ConvertViewModel

    @Before
    fun setUp() {
        val clip = System.getenv("AMVC_HOST_LIB")?.let { File(it, "clip.mkv") }
        assumeTrue("AMVC_HOST_LIB is not set", clip != null)
        // Each test has its own app; the database object of the one before is of no use.
        (AmvcDatabase::class.java.declaredFields + AmvcDatabase.Companion::class.java.declaredFields)
            .filter { it.type == AmvcDatabase::class.java }.forEach { it.isAccessible = true; it.set(null, null) }
        FolderProvider.root = Files.createTempDirectory("amvc-convert").toFile()
        FolderProvider.canRename = true
        source = clip!!.copyTo(File(folder, "clip.mkv"))
        Robolectric.buildContentProvider(FolderProviderAdapter::class.java).create(ProviderInfo().apply {
            authority = FolderProvider.AUTHORITY
            exported = true
            grantUriPermissions = true
            readPermission = Manifest.permission.MANAGE_DOCUMENTS
            writePermission = Manifest.permission.MANAGE_DOCUMENTS
        })
        WorkManagerTestInitHelper.initializeTestWorkManager(
            app, Configuration.Builder().setMinimumLoggingLevel(Log.INFO).build(),
            WorkManagerTestInitHelper.ExecutorsMode.PRESERVE_EXECUTORS,
        )
        ShadowLog.stream = System.out
        app.registerReceiver(ConvertActionReceiver(), IntentFilter().apply {
            listOf(ConvertController.ACTION_PAUSE, ConvertController.ACTION_CANCEL, ConvertController.ACTION_RESUME).forEach(::addAction)
        })
    }

    @After
    fun stopAll() {
        if (!::vm.isInitialized) return
        ConvertController.running.value?.let { ConvertController.requestStop(it, StopReason.CANCEL) }
        until("quiet") { ConvertController.running.value == null }
        folder.deleteRecursively()
    }

    // ---- steps ---------------------------------------------------------------------------------

    private fun until(what: String, seconds: Int = 120, condition: () -> Boolean) {
        val end = System.nanoTime() + seconds * 1_000_000_000L
        while (!condition()) {
            if (System.nanoTime() > end) fail("no $what; item ${dao.latestItem()}; files ${folder.list()?.toList()}")
            Thread.sleep(10)
        }
    }

    /** Picks the folder and the clip, checks, and presses Start on the sheet. */
    private fun startFromTab(): Long {
        vm = ConvertViewModel(app)
        vm.pickOutput(folderUri())
        vm.pickSource(DocumentsContract.buildDocumentUriUsingTree(folderUri(), "${FolderProvider.ROOT}/${source.name}"))
        until("probe") { vm.state.value.source != null }
        vm.checkBeforeStart()
        until("preflight") { vm.state.value.preflight != null || vm.state.value.error != null }
        assertNull(vm.state.value.error)
        vm.start()
        until("item on the tab") { vm.state.value.item != null }
        return vm.state.value.item!!.id
    }

    private fun state(id: Long) = dao.item(id)!!.itemState
    private fun progress(id: Long) = ConvertController.live.value?.takeIf { it.itemId == id }?.progress

    private fun reach(id: Long, frames: Long) {
        until("frame $frames") { (progress(id)?.outputFrames ?: 0) >= frames || state(id).finished }
        assertEquals("the conversion ended too early for this test", ItemState.RUNNING, state(id))
    }

    private fun stopped(id: Long, state: ItemState) =
        until(state.name) { state(id) == state && ConvertController.running.value == null }

    private fun finish(id: Long) {
        until("the end") { state(id).finished }
        assertEquals(dao.item(id)!!.reason, ItemState.DONE, state(id))
    }

    private fun running(id: Long): Notification? = notes.getNotification(ConvertWorker.notificationId(id))
    private fun after(id: Long): Notification? = notes.getNotification(ConvertWorker.notificationId(id) + 1)
    private fun Notification.title() = extras.getCharSequence(Notification.EXTRA_TITLE).toString()
    private fun Notification.lines() = extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString().lines()
    private fun Notification.buttons() = actions.orEmpty().map { it.title.toString() }
    private fun Notification.press(button: String) = actions.first { it.title == button }.actionIntent.send()

    private val output get() = File(folder, "[AMV] clip.amv")
    private fun files() = folder.list()!!.toSet()

    private fun <T> read(f: File, block: (ChannelIo) -> T): T = RandomAccessFile(f, "r").use { block(ChannelIo(it.channel)) }
    private fun checkOutput() = read(output) { io ->
        val frames = AmvReader(io).scan().videoChunks
        assertTrue("$frames frames", frames in 3000L..3003L)   // 2 min; the sound ends a few ms after the pictures
        assertNull(AmvVerify.problem(io, AmvParams(160, 128, 25), frames, 120_000_000))
    }
    private fun pictures(f: File): List<Int> =
        read(f) { io -> AmvReader(io).let { r -> r.chunks().filter { it.stream == 0 }.map { r.data(it).contentHashCode() }.toList() } }

    // ---- tests ---------------------------------------------------------------------------------

    @Test
    fun wholeConversion() {
        val id = startFromTab()
        lateinit var note: Notification
        until("a progress notification") { running(id)?.takeIf { "left" in it.title() }?.also { note = it } != null }
        assertTrue(note.title(), note.title().matches(Regex("""\d+% · \d+:\d\d left""")))
        assertEquals("clip.mkv", note.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals("clip.mkv", note.lines()[0])
        assertTrue(note.lines()[1], note.lines()[1].matches(Regex("""[\d.]+ fps · software \(FFmpeg\)""")))
        assertEquals(listOf("Pause", "Cancel"), note.buttons())
        finish(id)
        checkOutput()
        assertEquals(setOf("clip.mkv", "[AMV] clip.amv"), files())
        assertEquals(emptyList<String>(), after(id)!!.buttons())
        until("done on the tab") { vm.state.value.item?.itemState == ItemState.DONE }
    }

    @Test
    fun aResumeCatchesUpAndGivesTheSamePictures() {
        val whole = startFromTab()
        finish(whole)
        vm.dismiss()
        until("an empty tab") { vm.state.value.item == null }
        val reference = File(folder, "reference").also { output.renameTo(it) }
        val id = startFromTab()
        reach(id, 200)
        vm.pause()
        stopped(id, ItemState.PAUSED)
        assertTrue(files().toString(), "[AMV] clip.amv.part" in files())
        val seen = mutableListOf<Double>()
        vm.resume()
        until("the output to go on") {
            progress(id)?.let { p -> p.catchUp?.let { seen.add(it.fraction) }; p.catchUp == null } == true || state(id).finished
        }
        assertTrue("nothing shown while catching up", seen.isNotEmpty())
        finish(id)
        checkOutput()
        assertArrayEquals(pictures(reference).toIntArray(), pictures(output).toIntArray())
    }

    @Test
    fun aFolderThatCannotRename() {
        FolderProvider.canRename = false
        finish(startFromTab())
        checkOutput()
        assertEquals(setOf("clip.mkv", "[AMV] clip.amv"), files())
    }

    @Test
    fun cancelWhilePausedAndWhileRunning() {
        val id = startFromTab()
        reach(id, 100)
        vm.pause()
        stopped(id, ItemState.PAUSED)
        until("paused on the tab") { vm.state.value.item?.itemState == ItemState.PAUSED }
        vm.cancel()
        until("cancelled") { state(id) == ItemState.CANCELLED }
        vm.resume()
        reach(id, 250)
        vm.cancel()
        stopped(id, ItemState.CANCELLED)
        vm.resume()
        finish(id)
        checkOutput()
        assertEquals(2, files().size)
    }

    @Test
    fun theNotificationsButtons() {
        val id = startFromTab()
        reach(id, 50)
        until("the progress notification") { running(id) != null }
        running(id)!!.press("Pause")
        stopped(id, ItemState.PAUSED)
        until("the paused notification") { after(id) != null }
        assertEquals("Paused", after(id)!!.title())
        assertEquals(listOf("Resume", "Cancel"), after(id)!!.buttons())
        after(id)!!.press("Resume")
        reach(id, 200)
        assertNull("the paused notification stays while running", after(id))
        until("the progress notification") { running(id) != null }
        running(id)!!.press("Pause")
        stopped(id, ItemState.PAUSED)
        until("the paused notification") { after(id) != null }
        after(id)!!.press("Cancel")
        until("cancelled") { state(id) == ItemState.CANCELLED && after(id)?.title() == "Cancelled" }
        assertEquals(emptyList<String>(), after(id)!!.buttons())
        until("cancelled on the tab") { vm.state.value.item?.itemState == ItemState.CANCELLED }
        vm.discard()
        until("discarded") { files() == setOf("clip.mkv") && vm.state.value.item == null && after(id) == null }
    }

    /** An item between WorkManager's attempts, and one that has used them up. */
    @Test
    fun waitingForTheNextAttemptOrFailed() {
        val id = startFromTab()
        reach(id, 100)
        vm.pause()
        stopped(id, ItemState.PAUSED)
        fun waiting() {
            dao.updateItem(dao.item(id)!!.copy(state = ItemState.INTERRUPTED.name, reason = "x; retrying"))
            ConvertController.changed()
            val later = OneTimeWorkRequestBuilder<ConvertWorker>().setInputData(workDataOf(ConvertWorker.KEY_ITEM to id))
                .setInitialDelay(1, TimeUnit.HOURS).build()
            WorkManager.getInstance(app).enqueueUniqueWork(ConvertController.workName(id), ExistingWorkPolicy.REPLACE, later).result.get()
        }
        waiting()
        vm.cancel()
        until("cancelled") { state(id) == ItemState.CANCELLED }
        waiting()
        vm.resume()
        reach(id, 200)
        vm.pause()
        stopped(id, ItemState.PAUSED)
        dao.updateItem(dao.item(id)!!.copy(state = ItemState.FAILED.name, reason = "x"))
        vm.resume()
        until("the end") { state(id) == ItemState.DONE }
        checkOutput()
    }

    @Test
    fun buttonsTappedManyTimes() {
        val id = startFromTab()
        reach(id, 50)
        vm.pause(); vm.resume(); vm.resume()
        Thread.sleep(300)
        vm.resume(); vm.pause(); vm.resume(); vm.resume()
        Thread.sleep(3000)
        vm.resume()
        until("the end") { state(id).finished }
        checkOutput()
    }

    @Test
    fun anUpdatePausesIt() {
        val id = startFromTab()
        reach(id, 100)
        assertEquals(Readiness.Ready, runBlocking { AmvcBusyHook.prepareForInstall() })
        assertEquals(ItemState.PAUSED, state(id))
        assertEquals(AmvcBusyHook.PAUSED_FOR_UPDATE, dao.item(id)!!.reason)
        vm.resume()
        finish(id)
        checkOutput()
    }

    @Test
    fun anExistingOutputIsKept() {
        output.writeText("mine")
        finish(startFromTab())
        assertEquals("mine", output.readText())
        assertEquals(3, files().size)
    }

    @Test
    fun theSourceIsGone() {
        val id = startFromTab()
        reach(id, 50)
        vm.pause()
        stopped(id, ItemState.PAUSED)
        source.delete()
        vm.resume()
        until("a stop") { state(id) == ItemState.INTERRUPTED }
        assertTrue(files().toString(), files().single().endsWith(".part"))
    }
}
