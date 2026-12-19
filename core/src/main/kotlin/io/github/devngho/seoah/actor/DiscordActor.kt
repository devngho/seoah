package io.github.devngho.seoah.actor
import club.minnced.discord.jdave.interop.JDaveSessionFactory
import dev.minn.jda.ktx.coroutines.await
import dev.minn.jda.ktx.events.listener
import dev.minn.jda.ktx.jdabuilder.intents
import dev.minn.jda.ktx.jdabuilder.light
import io.github.devngho.seoah.audio.ASRProvider
import io.github.devngho.seoah.audio.TTSProvider
import io.github.devngho.seoah.audio.wav
import io.github.devngho.seoah.config.ConfigProvider
import io.github.devngho.seoah.lm.LMProvider
import io.github.devngho.seoah.session.Attachment
import io.github.devngho.seoah.session.Session
import io.github.devngho.seoah.session.UserMessage
import io.github.devngho.seoah.tool.Conversation
import io.github.devngho.seoah.tool.Tool
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import net.dv8tion.jda.api.Permission
import net.dv8tion.jda.api.audio.AudioModuleConfig
import net.dv8tion.jda.api.entities.Activity
import net.dv8tion.jda.api.entities.Guild
import net.dv8tion.jda.api.entities.Message
import net.dv8tion.jda.api.entities.User
import net.dv8tion.jda.api.entities.channel.middleman.AudioChannel
import net.dv8tion.jda.api.entities.channel.middleman.MessageChannel
import net.dv8tion.jda.api.events.message.MessageReceivedEvent
import net.dv8tion.jda.api.requests.GatewayIntent
import net.dv8tion.jda.api.utils.FileUpload
import net.dv8tion.jda.api.utils.MemberCachePolicy
import net.dv8tion.jda.api.utils.cache.CacheFlag
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class DiscordActor(
    val configProvider: ConfigProvider,
    val lmProvider: LMProvider,
    val tools: List<Tool>,
    val asr: ASRProvider,
    val tts: TTSProvider,
) : Actor {
    /**
     * A message on its way into a session, and how long to wait for follow-ups before replying to it.
     * A [filler] ("응", "음") doesn't interrupt a reply in progress.
     */
    private class Incoming(
        val message: UserMessage,
        val debounce: Duration,
        val filler: Boolean = false,
        /** Completed once the message was answered, noted, or folded into a later reply. */
        val handled: CompletableDeferred<Unit>? = null,
    )

    private class VoiceConnection(
        val channelId: Long,
        val voice: DiscordVoice,
        val listening: Job,
    )

    private val logger = KotlinLogging.logger {}
    private val avatar by lazy { Avatar(configProvider.config.discord.avatarChannelId) }
    private val director by lazy { BroadcastDirector(configProvider.config.director) }

    /** By channel: speech runs apart from the replies that queue it (see [Speaker]). */
    private val speakers = ConcurrentHashMap<Long, Speaker>()

    /** The channels where seoah is generating a reply right now. */
    private val replying = ConcurrentHashMap.newKeySet<Long>()

    val jda by lazy {
        light(configProvider.config.discord.token, enableCoroutines = true) {
            setActivity(
                configProvider.config.lmConfig.model.let {
                    Activity.customStatus(it)
                },
            )

            intents += GatewayIntent.MESSAGE_CONTENT

            // voice: who is in which channel, and Discord's end-to-end encryption
            intents += GatewayIntent.GUILD_VOICE_STATES
            enableCache(CacheFlag.VOICE_STATE)
            setMemberCachePolicy(MemberCachePolicy.VOICE)
            setAudioModuleConfig(AudioModuleConfig().withDaveSessionFactory(JDaveSessionFactory()))
        }
    }

    /** Messages are loaded (images downloaded, speech transcribed) in the order they arrived. */
    private val inboxes = ConcurrentHashMap<Long, SendChannel<suspend () -> Incoming?>>()
    private val disabledChannels = ConcurrentHashMap.newKeySet<Long>()

    /** Name → id of everyone seen so far, so a name the model writes can be turned back into a mention. */
    private val userIds = ConcurrentHashMap<String, Long>()

    /** By guild: Discord allows one voice connection per guild. */
    private val voiceConnections = ConcurrentHashMap<Long, VoiceConnection>()

    override suspend fun run() =
        coroutineScope {
            println("kawaii seoah-chan")
            launch(Dispatchers.IO) { avatar.run() }
            val command = configProvider.config.discord.avatarCommand
            if (command.isNotEmpty()) launch(Dispatchers.IO) { avatar.runBridge(command) }

            jda.listener<MessageReceivedEvent> { event ->
                if (event.author.idLong == event.jda.selfUser.idLong) return@listener

                val channel = event.channel
                val broadcast = configProvider.config.broadcast.selects(channel.idLong)

                when (event.message.contentRaw) {
                    "[seoah auto start]", "[seoah auto stop]", "[seoah auto status]" -> {
                        if (!broadcast || event.author.isBot || event.isWebhookMessage || !event.isFromGuild) return@listener
                        if (event.member?.hasPermission(event.guildChannel, Permission.MANAGE_CHANNEL) != true) return@listener
                        val status =
                            when (event.message.contentRaw) {
                                "[seoah auto stop]" -> {
                                    director.stop()
                                    "자율 진행을 중지했어요."
                                }

                                "[seoah auto start]" -> {
                                    when {
                                        channel.idLong in disabledChannels -> {
                                            "먼저 [seoah on]으로 켜 주세요."
                                        }

                                        configProvider.config.tts.provider == "none" -> {
                                            "먼저 TTS를 설정해 주세요."
                                        }

                                        else -> {
                                            this@coroutineScope.inbox(channel)
                                            if (director.start()) "자율 진행을 시작해요." else "이미 자율 진행 중이에요."
                                        }
                                    }
                                }

                                else -> {
                                    if (director.running) "자율 진행 중이에요." else "자율 진행 대기 중이에요."
                                }
                            }
                        channel.sendMessage("`$status`").queue()
                        return@listener
                    }

                    "[seoah off]" -> {
                        logger.info { "Disabling seoah in channel ${channel.name} (${channel.id})" }
                        disabledChannels += channel.idLong
                        if (broadcast) director.stop()
                        return@listener
                    }

                    "[seoah on]" -> {
                        logger.info { "Enabling seoah in channel ${channel.name} (${channel.id})" }
                        disabledChannels -= channel.idLong
                        return@listener
                    }

                    "[seoah avatar]" -> {
                        if (event.author.isBot || event.isWebhookMessage) return@listener
                        val enabled = avatar.toggle(channel.idLong)
                        channel.sendMessage(if (enabled) "`이 채널에서 아바타를 켰어요.`" else "`아바타를 껐어요.`").queue()
                        return@listener
                    }

                    "[seoah join]" -> {
                        joinVoice(event)
                        return@listener
                    }

                    "[seoah leave]" -> {
                        if (event.isFromGuild) leaveVoice(event.guild)
                        return@listener
                    }
                }

                if (channel.idLong in disabledChannels) return@listener

                if (broadcast) director.activity()
                val message = event.message
                val debounce = configProvider.config.discord.debounceMs.milliseconds

                inbox(channel).send { Incoming(message.toUserMessage(), debounce) }
            }

            if (configProvider.config.chzzk.enabled) launch { chzzk(this@coroutineScope) }
            runInterruptible(Dispatchers.IO) { jda.awaitShutdown() }
            coroutineContext.cancelChildren()
        }

    /**
     * Viewer chat joins the broadcast channel's conversation, so seoah has one memory on air: what happens in a
     * game there, she also knows when viewers talk about it. A batch waits until she is between replies (said ones
     * included), so chat never cuts one short and she reacts to no more chat than she can say.
     */
    private suspend fun chzzk(scope: CoroutineScope) {
        val config = configProvider.config
        val output = config.broadcast
        if (!output.enabled || config.tts.provider == "none") {
            logger.warn { "CHZZK requires broadcast output and TTS" }
            return
        }
        runInterruptible(Dispatchers.IO) { jda.awaitReady() }
        val channel =
            jda.getChannelById(MessageChannel::class.java, output.channelId) ?: run {
                logger.warn { "CHZZK needs the broadcast channel ${output.channelId}, which the bot cannot see" }
                return
            }
        val enabled = { output.channelId !in disabledChannels }
        ChzzkChat(config.chzzk).run(enabled, director::activity) { prompt ->
            while (channel.idLong in replying) delay(200.milliseconds)
            if (!enabled()) return@run

            val handled = CompletableDeferred<Unit>()
            scope.inbox(channel).send { Incoming(UserMessage(prompt), Duration.ZERO, handled = handled) }
            handled.await()
        }
    }

    private fun CoroutineScope.inbox(channel: MessageChannel): SendChannel<suspend () -> Incoming?> =
        inboxes.computeIfAbsent(channel.idLong) { conversation(channel) }

    private fun CoroutineScope.conversation(channel: MessageChannel): SendChannel<suspend () -> Incoming?> {
        val inbox = Channel<suspend () -> Incoming?>(Channel.UNLIMITED)
        val session = Session(lmProvider, tools)
        val onAir = configProvider.config.broadcast.selects(channel.idLong)
        if (onAir) {
            launch {
                val speaker = speakers.computeIfAbsent(channel.idLong) { Speaker() }
                director.run(awaitSilence = { speaker.say {} }) { cue ->
                    if (channel.idLong !in disabledChannels) reply(channel, session, cue)
                }
            }
        }

        launch {
            // Any new message cancels the running reply (after the sentence being said) and restarts the debounce,
            // except a filler during a reply: it is only noted, and seoah keeps talking.
            inbox
                .consumeAsFlow()
                .mapNotNull { it() }
                .filter { incoming ->
                    val noted = incoming.filler && channel.idLong in replying
                    if (noted) {
                        session.receive(incoming.message)
                        incoming.handled?.complete(Unit)
                    }
                    !noted
                }.collectLatest { incoming ->
                    try {
                        val respond: suspend () -> Unit = {
                            session.receive(incoming.message)
                            delay(incoming.debounce)
                            replying += channel.idLong
                            // lets tools tell seoah about things that happen later, like a move on the gomoku page
                            withContext(Conversation { note -> inbox.send { Incoming(UserMessage(note), Duration.ZERO) } }) {
                                reply(channel, session)
                            }
                        }
                        if (onAir) director.foreground(respond) else respond()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logger.error(e) { "Failed to respond in ${channel.name} (${channel.id})" }
                    } finally {
                        replying -= channel.idLong
                        // also when a newer message cut this one short: the reply to that one covers it
                        incoming.handled?.complete(Unit)
                    }
                }
        }

        return inbox
    }

    private suspend fun reply(
        channel: MessageChannel,
        session: Session,
        autoCue: String? = null,
    ) = coroutineScope {
        val typing =
            launch {
                while (true) {
                    channel.sendTyping().await()
                    delay(5.seconds)
                }
            }

        try {
            var sent = false
            val speaker = speakers.computeIfAbsent(channel.idLong) { Speaker() }

            val send: suspend (String) -> Unit = { sentence ->
                speaker.say {
                    // Said by the speaker, apart from the reply: a new message (a game move on the page) cuts the reply
                    // short at once, without waiting for this sentence, and the rest of it is never said.
                    // looked up per sentence: the bot may join or leave mid-reply
                    val voice = voiceConnections.values.find { it.channelId == channel.idLong }?.voice

                    // In voice the sentence is spoken first and written after: one cut off mid-speech is not
                    // delivered, so it isn't written. Elsewhere its audio is attached to the message, like the old bot.
                    val cue = avatar.prepare(channel.idLong, sentence)
                    val broadcast = configProvider.config.broadcast.takeIf { it.selects(channel.idLong) }
                    val live = broadcast != null || voice != null
                    val spoken =
                        live &&
                            speech(false) {
                                try {
                                    val pcm = tts.synthesize(sentence)
                                    val observe = cue?.let { it::audio }
                                    if (broadcast != null) {
                                        BroadcastAudio(broadcast.sink).play(pcm, voice.takeIf { broadcast.mirrorDiscord }, observe)
                                    } else {
                                        checkNotNull(voice).play(pcm, observe)
                                    }
                                } finally {
                                    cue?.stop()
                                }
                            }
                    val recording = if (!live) speech(null) { record(sentence) } else null

                    // a short pause between written-only sentences, so they read like typing
                    if (sent && !spoken) delay(500.milliseconds)

                    if (autoCue != null && !spoken) {
                        director.stop()
                        logger.warn { "Autonomous rehearsal stopped: no speech output" }
                        return@say
                    }
                    val messages = (if (autoCue == null) sentence.withMentions() else sentence).chunked(MAX_MESSAGE_LENGTH)
                    messages.forEachIndexed { index, text ->
                        val message = channel.sendMessage(text)
                        if (autoCue != null) message.setAllowedMentions(emptySet())
                        if (recording != null && index == messages.lastIndex) {
                            message.addFiles(FileUpload.fromData(recording, "output.wav"))
                        }
                        message.await()
                    }
                    if (!spoken) cue?.textDelivered()
                    sent = true
                }
            }
            if (autoCue != null) {
                session.adLib(autoCue, send)
            } else {
                session.respond(
                    onToolCall = { channel.sendMessage("`함수를 호출함: ${it.name} ${it.args}`").await() },
                    send = send,
                )
            }
        } finally {
            typing.cancel()
        }
    }

    /** Runs a TTS step. A reply must not fail because its speech did, so errors fall back to [fallback]. */
    private suspend fun <T> speech(
        fallback: T,
        block: suspend () -> T,
    ): T =
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn(e) { "Failed to synthesize or play speech" }
            fallback
        }

    /** [sentence] spoken, as a wav file; null when the TTS has nothing to say. */
    private suspend fun record(sentence: String): ByteArray? {
        val pcm = ByteArrayOutputStream()
        tts.synthesize(sentence).collect { pcm.write(it) }

        return pcm.toByteArray().takeIf { it.isNotEmpty() }?.let { wav(it, TTSProvider.SAMPLE_RATE) }
    }

    /** Joins the voice channel whose chat the command was sent in, or else the one its author is in. */
    private fun CoroutineScope.joinVoice(event: MessageReceivedEvent) {
        val audioChannel = event.channel as? AudioChannel ?: event.member?.voiceState?.channel
        // a voice channel's own chat is where its conversation is written
        val chat = audioChannel as? MessageChannel

        if (audioChannel == null || chat == null) {
            event.channel.sendMessage("`음성 채널을 찾을 수 없음`").queue()
            return
        }

        val guild = audioChannel.guild
        leaveVoice(guild)

        val voice = DiscordVoice()
        val listening =
            launch {
                voice.utterances { user, pcm ->
                    if (chat.idLong !in disabledChannels) inbox(chat).send { transcribe(user, pcm, chat) }
                }
            }

        logger.info { "Joining voice channel ${audioChannel.name} (${audioChannel.id})" }
        voiceConnections[guild.idLong] = VoiceConnection(audioChannel.idLong, voice, listening)
        guild.audioManager.apply {
            receivingHandler = voice
            sendingHandler = voice
            openAudioConnection(audioChannel)
        }
    }

    private fun leaveVoice(guild: Guild) {
        val connection = voiceConnections.remove(guild.idLong) ?: return

        logger.info { "Leaving voice channel ${connection.channelId}" }
        connection.voice.close()
        connection.listening.cancel()
        guild.audioManager.apply {
            closeAudioConnection()
            receivingHandler = null
            sendingHandler = null
        }
    }

    /**
     * Speech needs no debounce: the silence that ended the utterance was the wait.
     * What was heard is also written to [chat], so people can see what seoah understood.
     */
    private suspend fun transcribe(
        user: User,
        pcm: ByteArray,
        chat: MessageChannel,
    ): Incoming? =
        try {
            userIds[user.name] = user.idLong
            asr
                .transcribe(pcm)
                .takeIf { it.isNotBlank() }
                ?.also { text ->
                    // the bot's own messages are ignored by the listener, so this is not read back as input
                    chat.sendMessage("🎤 **${user.effectiveName}**: $text").setAllowedMentions(emptySet()).queue()
                }?.let { Incoming(UserMessage("${user.name} said: $it"), Duration.ZERO, isFiller(it)) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn(e) { "Failed to transcribe ${user.name}" }
            null
        }

    private suspend fun Message.toUserMessage(): UserMessage {
        val files =
            attachments
                .filter { it.contentType != null && it.size <= MAX_ATTACHMENT_BYTES }
                .filter { it.isImage || it.contentType!!.startsWith("audio/") }
                .mapNotNull { file ->
                    try {
                        val stream = file.proxy.download().await()
                        // without parameters: Discord may send e.g. "audio/ogg; codecs=opus"
                        Attachment(file.contentType!!.substringBefore(';'), withContext(Dispatchers.IO) { stream.use { it.readBytes() } })
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logger.warn(e) { "Failed to download ${file.fileName}" }
                        null
                    }
                }

        (mentions.users + author + listOfNotNull(referencedMessage?.author)).forEach { userIds[it.name] = it.idLong }

        return UserMessage("${author.name}${replyNote()} said: ${contentWithNames()}", files)
    }

    /** " (replying to name: "quote")" when this message is a reply, else empty. */
    private fun Message.replyNote(): String {
        val replied = referencedMessage ?: return ""
        val quote = replied.contentWithNames().take(MAX_QUOTE_LENGTH)
        return if (quote.isEmpty()) {
            " (replying to ${replied.author.name})"
        } else {
            " (replying to ${replied.author.name}: \"$quote\")"
        }
    }

    /** The message's text, with mentions written by the same username its author goes by in "said". */
    private fun Message.contentWithNames(): String {
        var text = contentRaw
        mentions.users.forEach { text = text.replace("<@${it.id}>", "@${it.name}").replace("<@!${it.id}>", "@${it.name}") }
        mentions.roles.forEach { text = text.replace("<@&${it.id}>", "@${it.name}") }
        mentions.channels.forEach { text = text.replace("<#${it.id}>", "#${it.name}") }
        mentions.customEmojis.forEach { text = text.replace(it.asMention, ":${it.name}:") }
        return text
    }

    /** Turns @username back into a real mention, for the users seen so far. */
    private fun String.withMentions(): String =
        MENTION.replace(this) { match ->
            val written = match.groupValues[1]
            val name = written.trimEnd('.') // a sentence may end right after the name
            userIds[name]?.let { "<@$it>${written.removePrefix(name)}" } ?: match.value
        }

    companion object {
        private val MENTION = Regex("@([A-Za-z0-9_.]+)")
        private const val MAX_ATTACHMENT_BYTES = 8 * 1024 * 1024
        private const val MAX_QUOTE_LENGTH = 200
        private const val MAX_MESSAGE_LENGTH = 2000
    }
}
