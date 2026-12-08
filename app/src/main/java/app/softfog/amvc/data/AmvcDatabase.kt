package app.softfog.amvc.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Update
import app.softfog.amvc.engine.amv.AmvCheckpoint
import app.softfog.amvc.engine.geom.FrameDecimator
import app.softfog.amvc.engine.job.JobCheckpoint
import app.softfog.amvc.engine.job.JobCounters

/** Item states (spec/07-ui.md, Queue). Stored by name. */
enum class ItemState { QUEUED, RUNNING, PAUSED, INTERRUPTED, CANCELLED, DONE, DONE_WITH_WARNINGS, NEEDS_ATTENTION, FAILED;
    val finished: Boolean get() = this == DONE || this == DONE_WITH_WARNINGS
    val resumable: Boolean get() = this == PAUSED || this == INTERRUPTED || this == CANCELLED || this == RUNNING || this == QUEUED
}

@Entity(tableName = "jobs")
data class JobEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    /** UTC, ISO 8601 with Z. */
    val createdUtc: String,
    val profileId: String,
    val outputTreeUri: String,
    val damagePolicy: String,
    val audioLanguage: String,
    /** SKIP, NUMBER or OVERWRITE. */
    val conflictPolicy: String,
    val namingTemplate: String,
)

/** The checkpoint row's columns (spec/05-resume-state.md, Checkpoint). */
data class CheckpointColumns(
    val byteOffset: Long,
    val videoFrames: Long,
    val muxAudioSamples: Long,
    val lastVideoOffset: Long,
    val paddedAudio: Long,
    val repeatedVideo: Long,
    val originUs: Long,
    val decShift: Long?,
    val decLastSlot: Long?,
    val decLastPts: Long?,
    val audioSamples: Long,
    val videoEnded: Boolean,
    val audioEnded: Boolean,
    val hardwareDecoder: String?,
    val damageErrors: Long,
    val leadingErrors: Long,
    val corruptPictures: Long,
    val repeatedFrames: Long,
    val droppedPictures: Long,
    val discontinuities: Long,
) {
    fun toCheckpoint() = JobCheckpoint(
        muxer = AmvCheckpoint(byteOffset, videoFrames, muxAudioSamples, lastVideoOffset, paddedAudio, repeatedVideo),
        originUs = originUs,
        decimator = if (decLastSlot == null) null else FrameDecimator.State(originUs, decShift ?: 0, decLastSlot, decLastPts ?: Long.MIN_VALUE),
        audioSamples = audioSamples,
        videoEnded = videoEnded,
        audioEnded = audioEnded,
        hardwareDecoder = hardwareDecoder,
        counters = JobCounters(damageErrors, leadingErrors, corruptPictures, repeatedFrames, droppedPictures, discontinuities),
    )

    companion object {
        fun of(cp: JobCheckpoint) = CheckpointColumns(
            cp.muxer.byteOffset, cp.muxer.videoFrames, cp.muxer.audioSamples, cp.muxer.lastVideoOffset,
            cp.muxer.paddedAudio, cp.muxer.repeatedVideo, cp.originUs,
            cp.decimator?.shiftSlots, cp.decimator?.lastSlot, cp.decimator?.lastPtsUs,
            cp.audioSamples, cp.videoEnded, cp.audioEnded, cp.hardwareDecoder,
            cp.counters.damageErrors, cp.counters.leadingErrors, cp.counters.corruptPictures,
            cp.counters.repeatedFrames, cp.counters.droppedPictures, cp.counters.discontinuities,
        )
    }
}

@Entity(
    tableName = "items",
    foreignKeys = [ForeignKey(entity = JobEntity::class, parentColumns = ["id"], childColumns = ["jobId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index("jobId")],
)
data class ItemEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val jobId: Long,
    val sourceUri: String,
    val sourceName: String,
    val durationUs: Long,
    val fpSize: Long,
    val fpModifiedMs: Long,
    val fpHead: String,
    val fpTail: String,
    /** Audio stream index, or null for none (silence). */
    val audioStream: Int?,
    val audioReason: String,
    /** The decoder for a new run: a MediaCodec name, or null for software; and why. */
    val decoder: String?,
    val decoderReason: String,
    val outputName: String,
    /** Document URIs of the `.part` file and, when finished, the output. */
    val partUri: String?,
    val outputUri: String?,
    val state: String,
    val reason: String?,
    @Embedded(prefix = "cp_") val checkpoint: CheckpointColumns?,
    val startedUtc: String?,
    val finishedUtc: String?,
) {
    val itemState: ItemState get() = ItemState.valueOf(state)
}

/** One finished conversion with its media facts and speed (feeds 08-estimation.md). */
@Entity(tableName = "runs", indices = [Index("itemId")])
data class RunEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val itemId: Long,
    val finishedUtc: String,
    val codec: String,
    val width: Int,
    val height: Int,
    val bits: Int,
    val sourceFps: Double?,
    val durationUs: Long,
    val decoder: String,
    val hardware: Boolean,
    val wallMs: Long,
    val outputFrames: Long,
    val outputBytes: Long,
    val device: String,
)

@Dao
interface ConvertDao {
    @Insert fun insertJob(job: JobEntity): Long
    @Insert fun insertItem(item: ItemEntity): Long
    @Update fun updateItem(item: ItemEntity)
    @Insert fun insertRun(run: RunEntity): Long

    @Query("SELECT * FROM jobs WHERE id = :id") fun job(id: Long): JobEntity?
    @Query("SELECT * FROM items WHERE id = :id") fun item(id: Long): ItemEntity?

    /** The newest item, finished or not (v0.1 shows one item at a time). */
    @Query("SELECT * FROM items ORDER BY id DESC LIMIT 1") fun latestItem(): ItemEntity?

    @Query("SELECT * FROM items WHERE state IN ('RUNNING', 'QUEUED')") fun activeItems(): List<ItemEntity>

    @Query("DELETE FROM jobs WHERE id = :id") fun deleteJob(id: Long)
}

@Database(entities = [JobEntity::class, ItemEntity::class, RunEntity::class], version = 1, exportSchema = true)
abstract class AmvcDatabase : RoomDatabase() {
    abstract fun dao(): ConvertDao

    companion object {
        @Volatile private var instance: AmvcDatabase? = null

        fun get(context: Context): AmvcDatabase = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(context.applicationContext, AmvcDatabase::class.java, "amvc.db")
                // Room's automatic mode falls back to the classic journal on low-RAM devices
                // such as the tablet (spec/05-resume-state.md, Database).
                .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
                .build()
                .also { instance = it }
        }
    }
}
