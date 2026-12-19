package io.github.devngho.seoah.actor

import io.github.devngho.seoah.config.DirectorConfig
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds

/** One operator-armed rehearsal. A fresh window cancels both the timer and any unfinished ad-lib. */
internal class BroadcastDirector(
    private val config: DirectorConfig,
) {
    // Only the collector spends turns. Interruptions reset silence, never the request budget.
    private class Rehearsal(
        var attempts: Int = 0,
    )

    private class Window(
        val rehearsal: Rehearsal,
    )

    private val window = MutableStateFlow<Window?>(null)
    private val floor = Mutex()
    private val logger = KotlinLogging.logger {}

    val running get() = window.value != null

    fun start() = window.compareAndSet(null, Window(Rehearsal()))

    fun stop() {
        window.value = null
    }

    fun activity() {
        window.update { it?.let { old -> Window(old.rehearsal) } }
    }

    /** Session generation cannot overlap. Normal events always preempt an ad-lib. */
    suspend fun foreground(block: suspend () -> Unit) {
        activity()
        floor.withLock {
            try {
                block()
            } finally {
                activity()
            }
        }
    }

    suspend fun run(
        awaitSilence: suspend () -> Unit,
        speak: suspend (String) -> Unit,
    ) {
        window.collectLatest { current ->
            if (current == null) return@collectLatest
            val rehearsal = current.rehearsal
            if (rehearsal.attempts >= config.maxTurns) {
                window.compareAndSet(current, null)
                return@collectLatest
            }
            // The last sentence can outlive its generating coroutine. Start the clock after playback.
            floor.withLock { awaitSilence() }
            delay(config.idleSeconds.seconds)
            floor.withLock {
                if (window.value !== current) return@withLock
                val turn = rehearsal.attempts++
                val delivered =
                    try {
                        withTimeoutOrNull(45.seconds) {
                            speak(prompt(turn))
                            true
                        } ?: false
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logger.warn { "Autonomous turn failed: ${e.javaClass.simpleName}" }
                        false
                    }
                val next = if (delivered && rehearsal.attempts < config.maxTurns) Window(rehearsal) else null
                if (window.compareAndSet(current, next) && next == null) {
                    logger.info { "Autonomous rehearsal ended" }
                }
            }
        }
    }

    private fun prompt(turn: Int): String {
        val topic = config.topics[(turn / 3) % config.topics.size]
        val direction =
            when (turn % 3) {
                0 -> "지금 대화와 자연스럽게 연결해서 ‘$topic’ 이야기로 넘어가 봐."
                1 -> "직전 이야기에서 한 가지를 골라 네 취향이나 구체적인 예를 덧붙여 봐."
                else -> "지금 주제에 대해 시청자가 가볍게 답할 수 있는 질문 하나를 던져 봐."
            }
        return "[방송 진행 메모 · 읽지 말 것] $direction 앞서 한 말은 반복하지 마. " +
            "채팅, 후원, 게임 상황을 지어내거나 도구를 쓰지 말고, 서아의 말만 한두 문장으로 해."
    }
}
