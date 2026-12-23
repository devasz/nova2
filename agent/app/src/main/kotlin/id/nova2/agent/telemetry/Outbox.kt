package id.nova2.agent.telemetry

import androidx.room.withTransaction
import java.util.UUID

/** ACK from the service slice's TelemetrySink implementation (null = no ack yet / failure). */
data class Ack(val batchId: String)

/** Implemented by the service wiring slice against WsGateway — telemetry must not import net/. */
interface TelemetrySink {
    suspend fun sendBatch(batchId: String, events: List<RedactedEvent>): Ack?
}

object BatchMath {
    const val MAX_EVENTS = 500
    const val MAX_BYTES = 256 * 1024

    /** Pure batching math: how many of [sizes] fit in one batch (JSON byte sizes, count cap 500, byte cap 256 KiB). */
    fun fit(sizes: List<Int>): Int {
        var count = 0
        var bytes = 0
        for (s in sizes) {
            if (count >= MAX_EVENTS) break
            if (count > 0 && bytes + s > MAX_BYTES) break
            bytes += s
            count++
        }
        return count
    }
}

/**
 * Transactional outbox: event write + batch assignment happen in one Room withTransaction;
 * batchId is stable across retries (rows keep it until acked), giving server-side idempotency.
 */
class Outbox(private val db: Nova2Db) {
    private val dao = db.outboxDao()

    suspend fun write(kind: String, event: RedactedEvent) {
        val row = when (kind) {
            "ui" -> UiEventRow(event.id, event.ts, event.pkg, data = event.dataJson)
            "input" -> InputEventRow(event.id, event.ts, event.pkg, data = event.dataJson)
            "touch" -> TouchEventRow(event.id, event.ts, event.pkg, data = event.dataJson)
            "app" -> AppUsageRow(event.id, event.ts, event.pkg, data = event.dataJson)
            else -> throw IllegalArgumentException("unknown kind $kind")
        }
        db.withTransaction {
            when (kind) {
                "ui" -> dao.insertUi(row as UiEventRow)
                "input" -> dao.insertInput(row as InputEventRow)
                "touch" -> dao.insertTouch(row as TouchEventRow)
                else -> dao.insertApp(row as AppUsageRow)
            }
        }
    }

    /** One drain attempt: assign a fresh batchId to up to one batch worth of unsynced rows, send, ack-handling. */
    suspend fun flush(sink: TelemetrySink): Boolean {
        val candidates = collectUnsynced(BatchMath.MAX_EVENTS)
        if (candidates.isEmpty()) return false
        val take = BatchMath.fit(candidates.map { it.data.encodeToByteArray().size })
        if (take == 0) return false // single event larger than 256 KiB: never fits, would loop forever
        val batch = candidates.take(take)
        val batchId = UUID.randomUUID().toString().lowercase()
        db.withTransaction { assignBatch(batchId, batch.map { it.id }) }
        val ack = sink.sendBatch(batchId, batch.map { it.toEvent() })
        return if (ack != null && ack.batchId == batchId) {
            db.withTransaction {
                dao.markSyncedUi(listOf(batchId)); dao.markSyncedInput(listOf(batchId))
                dao.markSyncedTouch(listOf(batchId)); dao.markSyncedApp(listOf(batchId))
                dao.deleteSyncedUi(); dao.deleteSyncedInput()
                dao.deleteSyncedTouch(); dao.deleteSyncedApp()
            }
            true
        } else {
            false // batchId stays on rows → same batch retried by SyncWorker's Result.retry()
        }
    }

    /** Ack known-good batches (e.g. ack arrives after worker death); ids must match the current rows' batchId. */
    suspend fun markSynced(batchIds: List<String>) {
        if (batchIds.isEmpty()) return
        db.withTransaction {
            dao.markSyncedUi(batchIds); dao.markSyncedInput(batchIds)
            dao.markSyncedTouch(batchIds); dao.markSyncedApp(batchIds)
            dao.deleteSyncedUi(); dao.deleteSyncedInput()
            dao.deleteSyncedTouch(); dao.deleteSyncedApp()
        }
    }

    private data class Candidate(val kind: String, val id: String, val data: String, val event: RedactedEvent)

    private suspend fun collectUnsynced(limit: Int): List<Candidate> {
        val c = mutableListOf<Candidate>()
        dao.unsyncedUi(limit).forEach { c += Candidate("ui", it.id, it.data, RedactedEvent(it.id, "ui", it.ts, it.pkg, it.data)) }
        if (c.size < limit) dao.unsyncedInput(limit - c.size).forEach { c += Candidate("input", it.id, it.data, RedactedEvent(it.id, "input", it.ts, it.pkg, it.data)) }
        if (c.size < limit) dao.unsyncedTouch(limit - c.size).forEach { c += Candidate("touch", it.id, it.data, RedactedEvent(it.id, "touch", it.ts, it.pkg, it.data)) }
        if (c.size < limit) dao.unsyncedApp(limit - c.size).forEach { c += Candidate("app", it.id, it.data, RedactedEvent(it.id, "app", it.ts, it.pkg, it.data)) }
        return c
    }

    private suspend fun assignBatch(batchId: String, ids: List<String>) {
        val c = candidatesById(ids)
        dao.assignBatchUi(batchId, c[0]); dao.assignBatchInput(batchId, c[1])
        dao.assignBatchTouch(batchId, c[2]); dao.assignBatchApp(batchId, c[3])
    }

    private suspend fun candidatesById(ids: List<String>): List<List<String>> {
        val byKind = mapOf(
            "ui" to dao.unsyncedUi(BatchMath.MAX_EVENTS),
            "input" to dao.unsyncedInput(BatchMath.MAX_EVENTS),
            "touch" to dao.unsyncedTouch(BatchMath.MAX_EVENTS),
            "app" to dao.unsyncedApp(BatchMath.MAX_EVENTS),
        )
        val idSet = ids.toSet()
        return listOf("ui", "input", "touch", "app").map { kind ->
            byKind.getValue(kind).filter { it.id in idSet }.map { it.id }
        }
    }

    private fun Candidate.toEvent() = event
}
