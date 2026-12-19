package io.github.devngho.seoah.session

import io.github.devngho.seoah.lm.LMChunk
import io.github.devngho.seoah.lm.LMProvider
import io.github.devngho.seoah.tool.Tool
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Replays one scripted step per request, one chunk per second. */
private class ScriptedLM(
    private vararg val steps: List<LMChunk>,
) : LMProvider {
    override val name = "scripted"
    val requests = mutableListOf<List<SessionItem>>()

    override fun stream(
        conversation: List<SessionItem>,
        tools: List<Tool>,
    ): Flow<LMChunk> =
        flow {
            requests += conversation
            steps[requests.size - 1].forEach {
                delay(1000)
                emit(it)
            }
        }
}

private class SlowTool : Tool {
    override val name = "slow"
    override val description = "takes ten seconds"
    var finished = false

    override suspend fun call(args: Map<String, Any?>): Map<String, Any?> {
        delay(10_000)
        finished = true
        return mapOf("status" to "done")
    }
}

private val signature = Opaque("scripted", mapOf("s" to "1"))
private val slowCall = ModelPart.ToolCall("call-1", "slow", emptyMap(), signature)

class SessionTest {
    @Test
    fun `ad lib shares context but never runs tools or saves the cue`() =
        runTest {
            val tool = SlowTool()
            val lm = ScriptedLM(listOf(LMChunk.ToolCall(slowCall), LMChunk.Text("One. Two. Three.")))
            val session = Session(lm, listOf(tool))
            val chat = UserMessage("last chat")
            session.receive(chat)
            val sent = mutableListOf<String>()
            session.adLib("private cue") { sent += it }
            assertEquals(listOf("One.", "Two."), sent)
            assertEquals(listOf<SessionItem>(chat, UserMessage("private cue")), lm.requests.single())
            assertEquals(listOf(chat, ModelMessage(listOf(ModelPart.Text("One. Two.")))), session.history.value)
            assertTrue(!tool.finished)
        }

    @Test
    fun `sends sentences and commits the finished reply with its signatures`() =
        runTest {
            val session = Session(ScriptedLM(listOf(LMChunk.Text("Hi! How "), LMChunk.Text("are you?!"), LMChunk.Text("", signature))))
            val sent = mutableListOf<String>()

            session.receive(UserMessage("hello"))
            session.respond { sent += it }

            assertEquals(listOf("Hi!", "How are you?!"), sent)
            assertEquals(
                listOf(UserMessage("hello"), ModelMessage(listOf(ModelPart.Text("Hi! How are you?!"), ModelPart.Text("", signature)))),
                session.history.value,
            )
        }

    @Test
    fun `an interrupted reply keeps only what was delivered, before later messages`() =
        runTest {
            val session =
                Session(
                    ScriptedLM(
                        listOf(LMChunk.Text("One. "), LMChunk.Text("Two. "), LMChunk.Text("Three. ", signature), LMChunk.Text("Four.")),
                    ),
                )
            val sent = mutableListOf<String>()

            session.receive(UserMessage("count"))
            val reply = launch { session.respond { sent += it } }
            advanceTimeBy(2500)
            session.receive(UserMessage("stop"))
            reply.cancelAndJoin()

            assertEquals(listOf("One.", "Two."), sent)
            assertEquals(
                listOf(UserMessage("count"), ModelMessage(listOf(ModelPart.Text("One. Two.$INTERRUPTED"))), UserMessage("stop")),
                session.history.value,
            )
        }

    @Test
    fun `a sentence send finishes despite an interruption counts as delivered`() =
        runTest {
            val session = Session(ScriptedLM(listOf(LMChunk.Text("One. "), LMChunk.Text("Two. "), LMChunk.Text("Three. "))))
            val sent = mutableListOf<String>()

            session.receive(UserMessage("count"))
            val reply =
                launch {
                    session.respond {
                        withContext(NonCancellable) { delay(5000) } // already being said: it will be finished
                        sent += it
                    }
                }
            advanceTimeBy(2000) // "One." is being spoken, "Two." is waiting
            reply.cancelAndJoin()

            assertEquals(listOf("One."), sent)
            assertEquals(
                listOf(UserMessage("count"), ModelMessage(listOf(ModelPart.Text("One.$INTERRUPTED")))),
                session.history.value,
            )
        }

    @Test
    fun `a sentence send gives up on when interrupted is not delivered`() =
        runTest {
            val session = Session(ScriptedLM(listOf(LMChunk.Text("One. "), LMChunk.Text("Two. "), LMChunk.Text("Three. "))))

            session.receive(UserMessage("count"))
            val reply =
                launch {
                    session.respond { if (it != "One.") delay(60_000) } // "Two." waits its turn and is withdrawn
                }
            advanceTimeBy(2500)
            reply.cancelAndJoin()

            assertEquals(
                listOf(UserMessage("count"), ModelMessage(listOf(ModelPart.Text("One.$INTERRUPTED")))),
                session.history.value,
            )
        }

    @Test
    fun `runs a tool call and continues with its result`() =
        runTest {
            val lm = ScriptedLM(listOf(LMChunk.Text("Wait."), LMChunk.ToolCall(slowCall)), listOf(LMChunk.Text("Done.")))
            val session = Session(lm, listOf(SlowTool()))
            val sent = mutableListOf<String>()
            val notified = mutableListOf<String>()

            session.receive(UserMessage("go"))
            session.respond(onToolCall = { notified += it.name }) { sent += it }

            val result = ToolResult("call-1", "slow", mapOf("status" to "done"))
            val firstStep = ModelMessage(listOf(ModelPart.Text("Wait."), slowCall))

            assertEquals(listOf("Wait.", "Done."), sent)
            assertEquals(listOf("slow"), notified)
            assertEquals(listOf(UserMessage("go"), firstStep, result), lm.requests[1])
            assertEquals(lm.requests[1] + ModelMessage(listOf(ModelPart.Text("Done."))), session.history.value)
        }

    @Test
    fun `a running tool call cannot be interrupted`() =
        runTest {
            val tool = SlowTool()
            val lm = ScriptedLM(listOf(LMChunk.ToolCall(slowCall)), listOf(LMChunk.Text("Done.")))
            val session = Session(lm, listOf(tool))

            session.receive(UserMessage("go"))
            val reply = launch { session.respond { } }
            advanceTimeBy(5000) // the tool is half-way
            val cancel = launch { reply.cancelAndJoin() }
            runCurrent()

            assertTrue(cancel.isActive, "cancellation must wait for the tool")
            cancel.join()

            assertTrue(tool.finished)
            assertEquals(1, lm.requests.size, "no further model step after the interruption")
            assertEquals(3, session.history.value.size)
            assertIs<ToolResult>(session.history.value.last())
        }

    @Test
    fun `a tool call starts while the words before it are still being sent`() =
        runTest {
            val tool = SlowTool()
            val lm =
                ScriptedLM(listOf(LMChunk.Text("One. "), LMChunk.Text("Two. "), LMChunk.ToolCall(slowCall)), listOf(LMChunk.Text("Done.")))
            val session = Session(lm, listOf(tool))
            val sent = mutableListOf<Pair<String, Long>>()
            var toolStartedAt = -1L

            session.receive(UserMessage("go"))
            session.respond(onToolCall = { toolStartedAt = testScheduler.currentTime }) {
                delay(20_000) // speaking takes a while
                sent += it to testScheduler.currentTime
            }

            // the call arrived at 3s, while "One." was still being spoken
            assertEquals(3000, toolStartedAt)
            assertEquals(21_000, sent[0].second)
            assertTrue(tool.finished)
            assertEquals(listOf("One.", "Two.", "Done."), sent.map { it.first })
        }

    @Test
    fun `tool calls of one step run one after another, in order`() =
        runTest {
            val order = mutableListOf<String>()
            val tool =
                object : Tool {
                    override val name = "slow"
                    override val description = "records its calls"

                    override suspend fun call(args: Map<String, Any?>): Map<String, Any?> {
                        order += "start ${args["n"]}"
                        delay(5000)
                        order += "end ${args["n"]}"
                        return emptyMap()
                    }
                }
            val first = ModelPart.ToolCall("a", "slow", mapOf("n" to 1))
            val second = ModelPart.ToolCall("b", "slow", mapOf("n" to 2))
            val session =
                Session(ScriptedLM(listOf(LMChunk.ToolCall(first), LMChunk.ToolCall(second)), listOf(LMChunk.Text("Done."))), listOf(tool))

            session.receive(UserMessage("go"))
            session.respond { }

            assertEquals(listOf("start 1", "end 1", "start 2", "end 2"), order)
        }

    @Test
    fun `a call already started is kept, with its result, when the reply is cut off`() =
        runTest {
            val tool = SlowTool()
            val session =
                Session(ScriptedLM(listOf(LMChunk.Text("Wait. "), LMChunk.ToolCall(slowCall), LMChunk.Text("more"))), listOf(tool))

            session.receive(UserMessage("go"))
            val reply = launch { session.respond { } }
            advanceTimeBy(2500)
            reply.cancelAndJoin()

            assertTrue(tool.finished)
            assertEquals(
                listOf(
                    UserMessage("go"),
                    ModelMessage(listOf(ModelPart.Text("Wait.$INTERRUPTED"), slowCall)),
                    ToolResult("call-1", "slow", mapOf("status" to "done")),
                ),
                session.history.value,
            )
        }

    @Test
    fun `tools see the reply's coroutine context`() =
        runTest {
            var seen: String? = null
            val tool =
                object : Tool {
                    override val name = "slow"
                    override val description = "reads its context"

                    override suspend fun call(args: Map<String, Any?>): Map<String, Any?> {
                        seen = currentCoroutineContext()[CoroutineName]?.name
                        return emptyMap()
                    }
                }
            val session = Session(ScriptedLM(listOf(LMChunk.ToolCall(slowCall)), listOf(LMChunk.Text("Done."))), listOf(tool))

            session.receive(UserMessage("go"))
            withContext(CoroutineName("reply")) { session.respond { } }

            assertEquals("reply", seen)
        }

    @Test
    fun `unknown and failing tools report errors to the model`() =
        runTest {
            val failing =
                object : Tool {
                    override val name = "slow"
                    override val description = "fails"

                    override suspend fun call(args: Map<String, Any?>): Map<String, Any?> = error("boom")
                }
            val unknown = ModelPart.ToolCall("call-2", "nope", emptyMap())
            val session =
                Session(
                    ScriptedLM(listOf(LMChunk.ToolCall(slowCall), LMChunk.ToolCall(unknown)), listOf(LMChunk.Text("Sorry."))),
                    listOf(failing),
                )

            session.receive(UserMessage("go"))
            session.respond { }

            assertEquals(
                listOf(
                    ToolResult("call-1", "slow", mapOf("error" to "boom")),
                    ToolResult(
                        "call-2",
                        "nope",
                        mapOf("error" to "Unknown tool: nope"),
                    ),
                ),
                session.history.value.filterIsInstance<ToolResult>(),
            )
        }
}
