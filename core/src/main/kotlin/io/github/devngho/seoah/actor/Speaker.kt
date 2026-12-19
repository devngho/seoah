package io.github.devngho.seoah.actor

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/**
 * Says sentences one at a time, in order, apart from the replies that queue them. A reply cut short by a new message
 * then stops at once, and the next one starts generating (and running its tools, like a game move) right away:
 * only the sentence being said is finished, after which the next reply's words follow. Sentences the cut-off reply
 * had queued but not started are dropped, so seoah never runs behind, talking about what is already past.
 */
class Speaker(scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)) {
    private class Entry(val job: suspend () -> Unit) {
        val started = CompletableDeferred<Unit>()
        var withdrawn = false // guarded by the speaker's lock
    }

    private val logger = KotlinLogging.logger {}
    private val lock = Any()
    private val queue = Channel<Entry>(Channel.UNLIMITED)

    init {
        scope.launch {
            for (entry in queue) {
                val go = synchronized(lock) { !entry.withdrawn && entry.started.complete(Unit) }
                if (!go) continue
                try {
                    entry.job()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // one sentence failing must not silence the rest
                    logger.warn(e) { "Failed to say a sentence" }
                }
            }
        }
    }

    /**
     * Queues [job], which says one sentence, and waits until it starts: once this returns, it will be said in full.
     * Cancelled before then, it is withdrawn and never said, and this throws.
     */
    suspend fun say(job: suspend () -> Unit) {
        val entry = Entry(job)
        queue.send(entry)
        try {
            entry.started.await()
        } catch (e: CancellationException) {
            val withdrawn = synchronized(lock) {
                if (entry.started.isCompleted) false else true.also { entry.withdrawn = true }
            }
            // started just as it was cancelled: it is being said, so it counts as delivered
            if (withdrawn) throw e
        }
    }
}
