package gallerybridge.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

@Serializable
enum class PlanStatus { PENDING, REJECTED, APPLIED, UNDONE }

/**
 * One photo in a plan. The fields after [toPath] are filled in once the move has been tried;
 * [movedName] can differ from [name] when Android renamed the file to avoid a clash.
 */
@Serializable
data class Move(
    val photoId: Long,
    val name: String,
    val fromPath: String,
    val toPath: String,
    val moved: Boolean = false,
    val movedName: String? = null,
    /** Shown to the owner, so in Thai like the rest of the app. */
    val error: String? = null,
)

@Serializable
data class Plan(
    val id: String,
    val title: String,
    val reason: String,
    val createdAtMs: Long,
    val moves: List<Move>,
    val status: PlanStatus = PlanStatus.PENDING,
) {
    val movedCount: Int get() = moves.count { it.moved }
    val failedCount: Int get() = moves.count { it.error != null }
}

/** Plans and their history, kept in one JSON file so an applied plan can be undone after a restart. */
class PlanStore(private val file: File) {
    private val json = Json { ignoreUnknownKeys = true }
    private var plans: List<Plan> = load()

    /** Called after every change, on the thread that made it. */
    @Volatile
    var onChange: () -> Unit = {}

    @Synchronized
    fun list(): List<Plan> = plans

    @Synchronized
    fun get(id: String): Plan? = plans.find { it.id == id }

    fun add(title: String, reason: String, moves: List<Move>, nowMs: Long): Plan {
        val plan = Plan(UUID.randomUUID().toString().take(8), title, reason, nowMs, moves)
        synchronized(this) {
            if (plans.count { it.status == PlanStatus.PENDING } >= MAX_PENDING) {
                throw ToolException("There are already $MAX_PENDING plans waiting. Ask the owner to review them in the app first.")
            }
            save(listOf(plan) + plans)
        }
        onChange()
        return plan
    }

    fun update(plan: Plan) {
        synchronized(this) { save(plans.map { if (it.id == plan.id) plan else it }) }
        onChange()
    }

    private fun save(next: List<Plan>) {
        val temp = File(file.path + ".tmp")
        temp.writeText(json.encodeToString(next))
        Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        plans = next
    }

    private fun load(): List<Plan> = if (file.exists()) json.decodeFromString(file.readText()) else emptyList()

    companion object {
        const val MAX_PENDING = 20
    }
}

/** Moves one file. Implemented with MediaStore in the app. */
interface MediaMover {
    /** Where the photo is now, or null when it no longer exists. */
    fun locate(photoId: Long): Location?

    /** Moves the photo, or throws. */
    fun move(photoId: Long, toPath: String, name: String)

    data class Location(val relativePath: String, val name: String)
}

/** Carries out and undoes plans. Only the app calls this, after the owner has approved. */
class PlanRunner(private val store: PlanStore, private val mover: MediaMover) {

    fun apply(id: String): Plan {
        val plan = store.get(id) ?: error("Unknown plan $id")
        check(plan.status == PlanStatus.PENDING) { "Plan $id is ${plan.status}" }
        return run(plan, PlanStatus.APPLIED) { move ->
            val now = mover.locate(move.photoId) ?: return@run move.copy(error = "ไม่มีรูปนี้ในเครื่องแล้ว")
            if (now.relativePath != move.fromPath) return@run move.copy(error = "รูปถูกย้ายไปที่อื่นหลังทำแผน")
            val after = moveAndCheck(move.photoId, move.toPath, now.name)
            move.copy(name = now.name, moved = true, movedName = after.name, error = null)
        }
    }

    fun undo(id: String): Plan {
        val plan = store.get(id) ?: error("Unknown plan $id")
        check(plan.status == PlanStatus.APPLIED) { "Plan $id is ${plan.status}" }
        return run(plan, PlanStatus.UNDONE) { move ->
            if (!move.moved && move.error != null) return@run move
            val now = mover.locate(move.photoId) ?: return@run move.copy(error = "ไม่มีรูปนี้ในเครื่องแล้ว")
            // Neither moved nor failed: the app was killed during apply. Where the photo is now tells which.
            if (!move.moved && now.relativePath != move.toPath) return@run move
            if (now.relativePath != move.toPath) return@run move.copy(error = "รูปถูกย้ายไปที่อื่นอีกครั้งหลังใช้แผนนี้")
            moveAndCheck(move.photoId, move.fromPath, move.name)
            move.copy(moved = false, movedName = null, error = null)
        }
    }

    private fun moveAndCheck(photoId: Long, toPath: String, name: String): MediaMover.Location {
        mover.move(photoId, toPath, name)
        val after = mover.locate(photoId)
        check(after != null && after.relativePath == toPath) { "Android ไม่ยอมย้ายไฟล์" }
        return after
    }

    /**
     * Saves progress as it goes: if the app is killed half way, the photos moved so far are on record
     * and can still be undone.
     */
    private fun run(plan: Plan, finalStatus: PlanStatus, step: (Move) -> Move): Plan {
        val moves = plan.moves.toMutableList()
        // An interrupted undo stays APPLIED so it can be run again; an interrupted apply counts as applied.
        var current = plan.copy(status = PlanStatus.APPLIED)
        store.update(current)
        for (i in moves.indices) {
            moves[i] = try {
                step(moves[i])
            } catch (e: Exception) {
                moves[i].copy(error = e.message ?: e.javaClass.simpleName)
            }
            if (i % SAVE_EVERY == SAVE_EVERY - 1) {
                current = current.copy(moves = moves.toList())
                store.update(current)
            }
        }
        // Photos that could not be put back keep the plan APPLIED, so undo can be tried again.
        val status = if (finalStatus == PlanStatus.UNDONE && moves.any { it.moved }) PlanStatus.APPLIED else finalStatus
        return current.copy(moves = moves.toList(), status = status).also(store::update)
    }

    private companion object {
        const val SAVE_EVERY = 25
    }
}
