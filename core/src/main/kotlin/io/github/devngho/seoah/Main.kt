package io.github.devngho.seoah

import io.github.devngho.seoah.actor.Actor
import io.github.devngho.seoah.actor.DiscordActor
import io.github.devngho.seoah.audio.ASRProvider
import io.github.devngho.seoah.audio.CosyVoiceTTS
import io.github.devngho.seoah.audio.GeminiASR
import io.github.devngho.seoah.audio.NoTTS
import io.github.devngho.seoah.audio.TTSProvider
import io.github.devngho.seoah.audio.WhisperASR
import io.github.devngho.seoah.config.ConfigProvider
import io.github.devngho.seoah.config.TOMLConfigProvider
import io.github.devngho.seoah.gomoku.GomokuEngine
import io.github.devngho.seoah.gomoku.GomokuGames
import io.github.devngho.seoah.lm.GeminiAIS
import io.github.devngho.seoah.lm.LMProvider
import io.github.devngho.seoah.tool.GomokuOpponentMove
import io.github.devngho.seoah.tool.GomokuPlayMove
import io.github.devngho.seoah.tool.StartGomokuGame
import io.github.devngho.seoah.tool.Tool
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import org.koin.core.context.startKoin
import org.koin.dsl.bind
import org.koin.dsl.module
import org.koin.mp.KoinPlatform
import org.koin.plugin.module.dsl.single

suspend fun main() =
    coroutineScope {
        startKoin {
            modules(
                module {
                    single<TOMLConfigProvider>() bind ConfigProvider::class
                    single { DiscordActor(get(), get(), getAll<Tool>(), get(), get()) } bind Actor::class

                    single<ASRProvider> {
                        when (get<ConfigProvider>().config.asr.provider) {
                            "none" -> ASRProvider { "" }
                            "gemini" -> GeminiASR(get())
                            "whisper", "koasr" -> WhisperASR(get())
                            else -> error("Unknown ASR provider")
                        }
                    }
                    single<TTSProvider> {
                        when (get<ConfigProvider>().config.tts.provider) {
                            "none" -> NoTTS()
                            "cosyvoice-cpp" -> CosyVoiceTTS(get())
                            else -> error("Unknown TTS provider")
                        }
                    }

                    single<GomokuEngine>()
                    single<GomokuGames>()
                    single<StartGomokuGame>() bind Tool::class
                    single<GomokuOpponentMove>() bind Tool::class
                    single<GomokuPlayMove>() bind Tool::class

                    single<LMProvider> {
                        when (get<ConfigProvider>().config.lmConfig.provider) {
                            "gemini-ai-studio" -> GeminiAIS(get())
                            else -> error("Unknown provider")
                        }
                    }
                },
            )
        }

        val koin = KoinPlatform.getKoin()

        // up by the time someone wants a game; a failure is retried then
        launch {
            try {
                koin.get<GomokuEngine>().start()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                KotlinLogging.logger {}.warn(e) { "Failed to start the gomoku engine" }
            }
        }

        val actor: Actor = koin.get()

        actor.run()
    }
