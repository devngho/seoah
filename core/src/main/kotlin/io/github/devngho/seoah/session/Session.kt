package io.github.devngho.seoah.session

import io.github.devngho.seoah.lm.LMChunk
import io.github.devngho.seoah.lm.LMProvider
import io.github.devngho.seoah.tool.Tool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

/** Ends a reply the user cut off. */
const val INTERRUPTED = " —"

class Session(
    private val lm: LMProvider,
    private val tools: List<Tool> = emptyList(),
) {
    private val _history = MutableStateFlow<List<SessionItem>>(emptyList())
    val history: StateFlow<List<SessionItem>> = _history.asStateFlow()

    fun receive(message: UserMessage) = _history.update { it + message }

    /** A brief tool-free aside. Keep the private cue out of history; remember only actual speech. */
    suspend fun adLib(
        cue: String,
        send: suspend (String) -> Unit,
    ) {
        val snapshot = history.value
        val spoken = mutableListOf<String>()
        try {
            lm
                .stream(snapshot + UserMessage(cue), emptyList())
                .filterIsInstance<LMChunk.Text>()
                .map { it.delta }
                .sentences()
                .take(2)
                .collect { sentence ->
                    val text = sentence.trim()
                    if (text.isNotEmpty()) {
                        require(text.length <= 240) { "Autonomous sentence too long" }
                        send(text)
                        spoken += text
                    }
                }
            check(spoken.isNotEmpty()) { "Empty autonomous turn" }
        } finally {
            if (spoken.isNotEmpty()) {
                commit(snapshot.size, listOf(ModelMessage(listOf(ModelPart.Text(spoken.joinToString(" "))))))
            }
        }
    }

    /**
     * Generates the next reply and hands it to [send] sentence by sentence, running any tools the model calls
     * ([onToolCall] is told before each one runs).
     *
     * Cancelling the caller interrupts generation, and [send] too: it decides what was delivered. Returning means
     * the sentence was (or surely will be) said in full, even if cancelled meanwhile; throwing means it never will be.
     * So speech needn't stop mid-sentence, nor hold up the next reply. Only sentences [send] returned from are
     * committed, and an interrupted reply ends with [INTERRUPTED] so the model knows the rest was never said.
     * Tool calls are the exception: each starts as soon as the model asks for it, while the words before it are
     * still being sent (a game move must not wait for speech), and runs to completion even if the reply is cut off;
     * then the call and its result are committed with whatever was delivered.
     */
    suspend fun respond(
        onToolCall: suspend (ModelPart.ToolCall) -> Unit = {},
        send: suspend (String) -> Unit,
    ) {
        // The reply is inserted here, so messages that arrive mid-reply stay after it.
        var anchor = _history.value.size

        while (true) {
            val (parts, runs) = generate(anchor, send, onToolCall)

            if (runs.isEmpty()) {
                if (parts.isNotEmpty()) commit(anchor, listOf(ModelMessage(parts)))
                return
            }

            // A call, its side effects and its result must stay together: history with a call but no result
            // (or a tool that ran but isn't in history) is inconsistent. So this can't be interrupted;
            // a pending cancellation takes effect right after.
            anchor =
                withContext(NonCancellable) {
                    commit(anchor, listOf(ModelMessage(parts)) + results(runs))
                }
            currentCoroutineContext().ensureActive()
        }
    }

    /** A model step's parts and its tool calls, already running. */
    private data class Step(
        val parts: List<ModelPart>,
        val runs: List<Run>,
    )

    private class Run(
        val call: ModelPart.ToolCall,
        val result: Deferred<Map<String, Any?>>,
    )

    private suspend fun results(runs: List<Run>) = runs.map { ToolResult(it.call.id, it.call.name, it.result.await()) }

    /**
     * Runs one model step, starting its tool calls as they arrive. Returns it uncommitted; if interrupted,
     * commits the delivered text, with any calls already started and their results, instead.
     */
    private suspend fun generate(
        anchor: Int,
        send: suspend (String) -> Unit,
        onToolCall: suspend (ModelPart.ToolCall) -> Unit,
    ): Step {
        val generated = mutableListOf<ModelPart>()
        val delivered = StringBuilder()
        val runs = mutableListOf<Run>()
        // Tools see the reply's context (e.g. its Conversation), but cancelling the reply doesn't stop them.
        val runner = CoroutineScope(currentCoroutineContext() + NonCancellable)

        try {
            lm
                .stream(_history.value.take(anchor), tools)
                .onEach { chunk ->
                    generated.append(chunk)
                    if (chunk is LMChunk.ToolCall) {
                        // one at a time, in order: a call may depend on the one before it
                        val previous = runs.lastOrNull()?.result
                        runs +=
                            Run(
                                chunk.call,
                                runner.async {
                                    previous?.join()
                                    execute(chunk.call, onToolCall)
                                },
                            )
                    }
                }.filterIsInstance<LMChunk.Text>()
                .map { it.delta }
                .sentences()
                .buffer() // generation keeps going while delivery is slow
                .collect { sentence ->
                    sentence.trim().takeIf { it.isNotEmpty() }?.let { send(it) }
                    delivered.append(sentence)
                }
        } catch (e: Throwable) {
            // Signatures and calls not yet started are dropped: they belong to a step the users never fully saw.
            // Started calls are kept, since their tools act whether or not the reply finishes.
            val parts =
                buildList {
                    if (delivered.isNotBlank()) {
                        add(ModelPart.Text(delivered.toString().trim() + if (e is CancellationException) INTERRUPTED else ""))
                    }
                    runs.forEach { add(it.call) }
                }
            if (parts.isNotEmpty()) withContext(NonCancellable) { commit(anchor, listOf(ModelMessage(parts)) + results(runs)) }
            throw e
        }

        return Step(generated, runs)
    }

    private suspend fun execute(
        call: ModelPart.ToolCall,
        onToolCall: suspend (ModelPart.ToolCall) -> Unit,
    ): Map<String, Any?> {
        val tool = tools.find { it.name == call.name } ?: return mapOf("error" to "Unknown tool: ${call.name}")

        // Telling the actor is best-effort; failing to do so must not stop the tool.
        try {
            onToolCall(call)
        } catch (_: Exception) {
        }

        return try {
            tool.call(call.args)
        } catch (e: Throwable) {
            mapOf("error" to (e.message ?: e.toString()))
        }
    }

    /** Inserts [items] at [anchor] and returns the position right after them. */
    private fun commit(
        anchor: Int,
        items: List<SessionItem>,
    ): Int {
        _history.update { it.take(anchor) + items + it.drop(anchor) }
        return anchor + items.size
    }
}

/** Merges streamed deltas into parts. A signed chunk stays its own part, since its signature covers only that part. */
private fun MutableList<ModelPart>.append(chunk: LMChunk) {
    val last = lastOrNull()

    when (chunk) {
        is LMChunk.Text -> {
            if (last is ModelPart.Text && last.providerData == null && chunk.providerData == null) {
                this[lastIndex] = last.copy(text = last.text + chunk.delta)
            } else {
                add(ModelPart.Text(chunk.delta, chunk.providerData))
            }
        }

        is LMChunk.Thought -> {
            if (last is ModelPart.Thought && last.providerData == null && chunk.providerData == null) {
                this[lastIndex] = last.copy(text = last.text + chunk.delta)
            } else {
                add(ModelPart.Thought(chunk.delta, chunk.providerData))
            }
        }

        is LMChunk.ToolCall -> {
            add(chunk.call)
        }

        is LMChunk.ProviderSpecific -> {
            add(ModelPart.ProviderSpecific(chunk.providerData))
        }
    }
}

// The lookahead keeps runs like "?!" together.
private val sentenceEnd = Regex("""(?:\. |[!?\n\r])(?![!?])""")

private val GROWING_ENDS = setOf("!", "?")

/** Splits text deltas after ". ", "!", "?" and line breaks. */
private fun Flow<String>.sentences(): Flow<String> =
    flow {
        var pending = ""

        collect { delta ->
            pending += delta
            while (true) {
                val match = sentenceEnd.find(pending) ?: break
                val end = match.range.last + 1
                // "?" or "!" at the very end may still grow into "?!", so wait for the next delta
                if (end == pending.length && match.value in GROWING_ENDS) break
                emit(pending.take(end))
                pending = pending.drop(end)
            }
        }

        if (pending.isNotEmpty()) emit(pending)
    }
