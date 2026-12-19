package io.github.devngho.seoah.tool

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * The conversation a tool is being called from, in the coroutine context of [Tool.call] when the actor provides it.
 * A tool that keeps working after its call (e.g. watching a game) keeps this to tell seoah what happened later.
 *
 * @param post adds a message to the conversation, as if from outside, and lets seoah reply to it
 */
class Conversation(val post: suspend (String) -> Unit) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<Conversation>
}
