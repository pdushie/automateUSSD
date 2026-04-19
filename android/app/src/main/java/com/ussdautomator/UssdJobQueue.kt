package com.ussdautomator

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.Semaphore

/**
 * Serialises USSD execution requests into a single-lane queue.
 *
 * Only one USSD job runs at a time (the bridge handles one session).
 * Callers block in [submit] until their turn — the HTTP connection thread
 * waits, but execution is always serialised.
 *
 * Completed/failed jobs are kept for [RETENTION_MS] (2 min) so the web UI
 * can display recent results, then pruned automatically.
 */
class UssdJobQueue {

    enum class Status { PENDING, RUNNING, COMPLETED, FAILED }

    data class Job(
        val id: String = UUID.randomUUID().toString(),
        val ussdCode: String,
        val repeatCount: Int,
        val createdAt: Long = System.currentTimeMillis(),
        @Volatile var status: Status = Status.PENDING,
        @Volatile var startedAt: Long? = null,
        @Volatile var completedAt: Long? = null,
        @Volatile var errorMessage: String? = null
    )

    // Single permit — only one job runs at a time.
    private val semaphore = Semaphore(1)

    // Insertion-ordered list; both pending and recently-completed entries live here.
    private val jobs = ConcurrentLinkedDeque<Job>()

    /**
     * Enqueue a job, wait for the bridge to become free, execute [block], return its result.
     * Thread-safe; multiple callers will queue up and each proceed in arrival order.
     */
    fun <T> submit(ussdCode: String, repeatCount: Int, block: () -> T): T {
        val job = Job(ussdCode = ussdCode, repeatCount = repeatCount)
        jobs.addLast(job)
        pruneOldJobs()
        return try {
            semaphore.acquire()          // blocks until previous job finishes
            job.status = Status.RUNNING
            job.startedAt = System.currentTimeMillis()
            try {
                val result = block()
                job.status = Status.COMPLETED
                result
            } catch (e: Exception) {
                job.status = Status.FAILED
                job.errorMessage = e.message
                throw e
            } finally {
                job.completedAt = System.currentTimeMillis()
                semaphore.release()
            }
        } catch (e: InterruptedException) {
            jobs.remove(job)
            Thread.currentThread().interrupt()
            throw RuntimeException("Job interrupted while waiting in queue", e)
        }
    }

    /**
     * Returns a JSON snapshot of the current queue state.
     * Includes all PENDING and RUNNING jobs, plus recently completed/failed jobs.
     */
    fun getSnapshot(): JSONArray {
        pruneOldJobs()
        val arr = JSONArray()
        var pendingPos = 0
        jobs.forEach { job ->
            if (job.status == Status.PENDING) pendingPos++
            arr.put(JSONObject().apply {
                put("id", job.id)
                put("ussdCode", job.ussdCode)
                put("repeatCount", job.repeatCount)
                put("status", job.status.name.lowercase())
                put("position", if (job.status == Status.PENDING) pendingPos else 0)
                put("createdAt", job.createdAt)
                job.startedAt?.let { put("startedAt", it) }
                job.completedAt?.let { put("completedAt", it) }
                job.errorMessage?.let { put("error", it) }
            })
        }
        return arr
    }

    fun getPendingCount(): Int = jobs.count { it.status == Status.PENDING }
    fun getRunningCount(): Int = jobs.count { it.status == Status.RUNNING }

    private fun pruneOldJobs() {
        val cutoff = System.currentTimeMillis() - RETENTION_MS
        jobs.removeIf { job ->
            (job.status == Status.COMPLETED || job.status == Status.FAILED) &&
                (job.completedAt ?: 0L) < cutoff
        }
    }

    companion object {
        private const val RETENTION_MS = 120_000L  // keep completed jobs for 2 minutes
    }
}
