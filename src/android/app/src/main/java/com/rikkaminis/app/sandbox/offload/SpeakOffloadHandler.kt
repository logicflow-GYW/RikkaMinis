package com.rikkaminis.app.sandbox.offload

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.Voice
import android.util.Log
import com.rikkaminis.app.sandbox.NativeOffloadHandler
import com.rikkaminis.app.sandbox.NativeOffloadRequest
import com.rikkaminis.app.sandbox.NativeOffloadResult
import com.rikkaminis.app.speech.TextToSpeechManager
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong

/**
 * android-speak — speak text aloud via Android TTS.
 *
 * T60: re-aligned with iOS `apple-speak` (NativeOffloads/SpeakOffload.m).
 * Subcommand model:
 *
 *   android-speak speak <text> [--voice tag] [--rate F] [--pitch F] [--volume F]
 *   android-speak stop
 *   android-speak voices [--language prefix]
 *
 * Back-compat: the legacy positional form (`android-speak Hello world`) still
 * works because the dispatcher falls through to `speak` when the first
 * positional isn't a known subcommand keyword. The legacy `--stop` flag is
 * also still honoured so any agent prompt that learned the old form before
 * this commit doesn't regress.
 *
 * Init order: TTS initialisation is asynchronous, so the first `speak` call
 * after boot can race and silently no-op on slower devices. We wait up to 2s
 * for init, and if still unready return a structured error so the model knows
 * speech didn't actually play.
 *
 * Voice resolution: iOS treats `--voice` as a BCP-47 language tag (passed to
 * `AVSpeechSynthesisVoice voiceWithLanguage:`). Android's TTS API exposes
 * voices by identifier AND by Locale. [fix/da1016-tts-voice] `--voice` is
 * resolved where the text is spoken: [TtsLanguagePolicy] pins the explicit
 * tag over the zh/en auto-detect (which used to overwrite it), and the result
 * body reports the language the engine actually accepted via
 * [TextToSpeechManager.currentLanguageTag] — a refused tag is no longer
 * echoed back as if it were in effect.
 */
class SpeakOffloadHandler internal constructor(createManager: () -> TextToSpeechManager) : NativeOffloadHandler {
    constructor(context: Context) : this({
        TextToSpeechManager().also { manager ->
            // Requests run on offload workers. Keep construction of the Android
            // engine on main, as it was when registration ran at app startup.
            Handler(Looper.getMainLooper()).post {
                try {
                    manager.init(context)
                } catch (e: Exception) {
                    // The caller's bounded wait returns the usual unavailable result.
                    Log.w(TAG, "Could not initialize TTS", e)
                }
            }
        }
    })

    // Concurrent first requests must share a single binding. Merely registering
    // the handler, printing help or stopping an idle app needs no speech service.
    private val engine = lazy(createManager)
    private val tts by engine

    // Orders "submit playback" against "stop". A speak request captures the
    // generation before it waits for async init; stop bumps it under the same
    // lock that guards the final playback submission. The lock is never held
    // during the bounded init wait, so stop stays immediate while a cold first
    // speak is still waiting for its engine.
    private val playbackLock = Any()
    private val stopGeneration = AtomicLong(0)

    override fun handle(request: NativeOffloadRequest): NativeOffloadResult {
        // [da1026-B] `--stop` / `--status` are read with hasFlag below, so they
        // must be declared boolean or the parser's greedy `--key value` branch
        // eats the next token (`android-speak --stop now` used to store
        // "now" as the value of `--stop` → hasFlag("stop") false → the
        // dispatcher reported "missing command" and the audio kept playing).
        val args = OffloadArgs(request.argv.drop(1), booleanFlags = setOf("stop", "status"))
        if (args.hasFlag("h", "help")) return NativeOffloadResult(0, HELP)

        // Legacy `--stop` flag — pre-T60 callers used it as a synonym for
        // the `stop` subcommand. Honour it before the subcommand dispatch
        // so old prompts keep working.
        if (args.hasFlag("stop")) return cmdStop(args)
        // Legacy `--status` is dropped from the iOS spec but kept on
        // Android as a debug aid (no iOS analogue). Same back-compat.
        if (args.hasFlag("status")) return buildStatus(args)

        val sub = args.positional.firstOrNull()
        return try {
            when (sub) {
                "speak" -> cmdSpeak(args, dropFirstPositional = true)
                "stop" -> cmdStop(args)
                "voices" -> cmdVoices(args)
                null -> NativeOffloadResult(2, "android-speak: missing command\n$HELP")
                else -> {
                    // Backwards-compat: treat the whole positional list as
                    // free-form text. Mirrors the pre-T60 invocation
                    // `android-speak Hello world`.
                    cmdSpeak(args, dropFirstPositional = false)
                }
            }
        } catch (e: Throwable) {
            Log.w(TAG, "uncaught: ${e.message}", e)
            val body = JSONObject()
                .put("error", "internal")
                .put("message", e.message ?: "unknown")
                .toString()
            NativeOffloadResult(1, OffloadOutput.formatBody(body, args) + "\n")
        }
    }

    // ── Subcommands ──────────────────────────────────────────────────────────

    private fun cmdSpeak(args: OffloadArgs, dropFirstPositional: Boolean): NativeOffloadResult {
        val requestGeneration = stopGeneration.get()
        val textParts = if (dropFirstPositional) args.positional.drop(1) else args.positional
        val text = (args.get("text") ?: textParts.joinToString(" ")).trim()
        if (text.isBlank()) {
            return NativeOffloadResult(2, "android-speak: missing <text>\n$HELP")
        }
        if (!waitForInit(2_000)) {
            val body = JSONObject()
                .put("error", "tts_unavailable")
                .put(
                    "message",
                    "No usable text-to-speech engine is installed on this device " +
                        "(common on Huawei HMS-only devices and some stripped China ROMs). " +
                        "Ask the user to install a TTS engine — on most devices " +
                        "'Google Text-to-speech' from the Play Store or an OEM equivalent works.",
                )
                .put("available_engines", JSONArray(tts.installedEngineNames()))
                .toString()
            return NativeOffloadResult(1, OffloadOutput.formatBody(body, args) + "\n")
        }

        // Voice / language: --voice is a caller-pinned BCP-47 language tag
        // (matches iOS). [fix/da1016-tts-voice] It is no longer applied
        // eagerly here — speak() resolves the utterance language in ONE place
        // (explicit tag wins over auto-detection, [TtsLanguagePolicy]); the
        // old eager setLanguage + unconditional re-detection inside speak()
        // meant every tag was silently overwritten by the zh/en guess.
        val voiceTag = args.get("voice")

        // [deep-audit-1044 A-07] Apply the tuning UNCONDITIONALLY, with the
        // defaults the CLI contract above documents. `tts` is a process-wide
        // singleton (registered once in MinisApp), so the old
        // `args.getDouble("x")?.let { tts.speechX = it }` form *skipped* the
        // assignment when the flag was absent and every later call inherited
        // the previous call's value — one `--volume 0` silenced the rest of
        // the process. Resolution lives in [TtsSpeakTuning] so the
        // absent-flag→default decision is testable without an engine.
        val tuning = TtsSpeakTuning.from(
            rate = args.getDouble("rate"),
            pitch = args.getDouble("pitch"),
            volume = args.getDouble("volume"),
        )
        val spoke = synchronized(playbackLock) {
            if (stopGeneration.get() != requestGeneration) {
                // A stop arrived while this request waited for init. Stop wins:
                // this request must not enqueue playback after stop returned.
                return stopped(args)
            }
            tts.speechRate = tuning.rate
            tts.speechPitch = tuning.pitch
            tts.speechVolume = tuning.volume
            tts.speak(text, explicitLanguage = voiceTag)
        }
        if (!spoke) {
            // [fix/da1016-tts-voice] Nothing was voiced. Distinguish an engine
            // that died mid-call from text that has nothing speakable after
            // cleanup (e.g. a message that was only a fenced code block) —
            // both used to be reported as "speaking".
            val preview = if (text.length > 100) text.take(100) + "..." else text
            val engineDown = !tts.isInitialized
            val body = JSONObject()
                .put("error", if (engineDown) "tts_unavailable" else "nothing_to_speak")
                .put(
                    "message",
                    if (engineDown) {
                        "TTS engine became unavailable"
                    } else {
                        "text has no speakable content after cleanup (markdown/URL stripping)"
                    },
                )
                .put("text", preview)
                .toString()
            return NativeOffloadResult(1, OffloadOutput.formatBody(body, args) + "\n")
        }
        val preview = if (text.length > 100) text.take(100) + "..." else text
        // [fix/da1016-tts-voice] Report the language the engine will actually
        // speak (accepted explicit tag, or the auto-detected one), not the
        // requested tag — a refused tag used to be echoed back as if chosen.
        val effectiveVoice = tts.currentLanguageTag() ?: "unknown"
        val body = JSONObject()
            .put("text", preview)
            .put("voice", effectiveVoice)
            .put("rate", tts.speechRate.toDouble())
            .put("pitch", tts.speechPitch.toDouble())
            .put("characters", text.length)
            .put("status", "speaking")
            .toString()
        return NativeOffloadResult(0, OffloadOutput.formatBody(body, args) + "\n")
    }

    private fun cmdStop(args: OffloadArgs): NativeOffloadResult {
        synchronized(playbackLock) {
            stopGeneration.incrementAndGet()
            if (engine.isInitialized() && tts.isInitialized) tts.stop()
        }
        return stopped(args)
    }

    private fun stopped(args: OffloadArgs): NativeOffloadResult {
        val body = JSONObject().put("status", "stopped").toString()
        return NativeOffloadResult(0, OffloadOutput.formatBody(body, args) + "\n")
    }

    /**
     * List installed voices. iOS returns id/name/language/quality/gender for
     * each `AVSpeechSynthesisVoice`. Android `TextToSpeech.voices` (API 21+)
     * exposes equivalent fields:
     *   - `Voice.name`            → both id+name (Android doesn't separate)
     *   - `Voice.locale.toLanguageTag()` → language
     *   - `Voice.quality`         → mapped to default/enhanced/premium
     *   - `Voice.features`        → no gender field, marked "unspecified"
     */
    private fun cmdVoices(args: OffloadArgs): NativeOffloadResult {
        if (!waitForInit(2_000)) {
            val body = JSONObject()
                .put("error", "tts_unavailable")
                .put("voices", JSONArray())
                .put("count", 0)
                .toString()
            return NativeOffloadResult(1, OffloadOutput.formatBody(body, args) + "\n")
        }
        val languagePrefix = args.get("language")
        val items = JSONArray()
        tts.availableVoices().forEach { v ->
            val tag = v.locale?.toLanguageTag() ?: ""
            if (!languagePrefix.isNullOrBlank() && !tag.startsWith(languagePrefix)) {
                return@forEach
            }
            val quality = when (v.quality) {
                Voice.QUALITY_VERY_HIGH, Voice.QUALITY_HIGH -> "premium"
                Voice.QUALITY_NORMAL -> "enhanced"
                else -> "default"
            }
            items.put(
                JSONObject()
                    .put("id", v.name ?: "")
                    .put("name", v.name ?: "")
                    .put("language", tag)
                    .put("quality", quality)
                    .put("gender", "unspecified"),
            )
        }
        val body = JSONObject()
            .put("voices", items)
            .put("count", items.length())
            .toString()
        return NativeOffloadResult(0, OffloadOutput.formatBody(body, args) + "\n")
    }

    // ── Diagnostics (Android-only, no iOS analogue) ──────────────────────────

    private fun buildStatus(args: OffloadArgs): NativeOffloadResult {
        val ready = waitForInit(500)
        val body = JSONObject()
            .put("ready", ready)
            .put("speaking", tts.isSpeaking.value)
            .put("rate", tts.speechRate.toDouble())
            .put("pitch", tts.speechPitch.toDouble())
            .put("available_engines", JSONArray(tts.installedEngineNames()))
        return NativeOffloadResult(0, OffloadOutput.formatBody(body.toString(2), args) + "\n")
    }

    private fun waitForInit(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!tts.isInitialized && System.currentTimeMillis() < deadline) {
            try { Thread.sleep(50) } catch (_: InterruptedException) { break }
        }
        return tts.isInitialized
    }

    companion object {
        private const val TAG = "SpeakOffload"
        private const val HELP = """android-speak — speak text aloud via Android TTS

Usage:
  android-speak <command> [options]

COMMANDS:
  speak       Synthesize speech from text
  voices      List available voices
  stop        Stop current speech

COMMON OPTIONS:
  --help, -h           Show this help message
  --compact            Minimize JSON output
  -q, --quiet          Output only data field

SPEAK OPTIONS:
  --text <string>      Text to speak (positional also accepted)
  --voice <tag>        BCP-47 language tag (e.g. en-US, zh-CN); pinned over
                       auto-detection instead of being overwritten by it
  --rate <0.1-3.0>     Speech rate (default: 1.0)
  --pitch <0.5-2.0>    Pitch multiplier (default: 1.0)
  --volume <0.0-1.0>   Volume (default: 1.0)

VOICES OPTIONS:
  --language <prefix>  Filter by language prefix (e.g. "en")

EXAMPLES:
  android-speak speak "Hello world"
  android-speak speak --text "Bonjour" --voice fr-FR --rate 0.5
  android-speak voices --language en
  android-speak stop

NOTES:
  Text is sanitized before synthesis: markdown syntax, fenced code blocks,
  emoji and bare URLs are stripped or rewritten ("link to <host>") instead of
  being read out verbatim. A text with nothing speakable (e.g. only a code
  block) returns {"error":"nothing_to_speak"} and nothing is played.
  The "voice" field reports the language the engine will actually use
  ("unknown" when the engine never accepted any tag).

Returns structured JSON on errors:
  {"error":"tts_unavailable","message":"...","available_engines":[...]}
"""
    }
}

/**
 * [deep-audit-1044 A-07] Per-call TTS tuning: the values one `android-speak`
 * invocation asks for, with the documented defaults filled in for absent flags.
 *
 * The TTS manager behind `android-speak` is a process-wide singleton whose
 * `speechRate` / `speechPitch` / `speechVolume` keep their last value, so "the
 * flag was absent" must resolve to the documented default rather than to
 * "leave whatever the previous call left behind" — one `--volume 0` used to
 * silence every later call in the process.
 *
 * Android-free by construction (three nullable doubles in, three floats out) so
 * the absent-flag decision is unit-testable; the manager still owns the
 * `coerceIn` clamps, which this type deliberately does not duplicate.
 */
internal data class TtsSpeakTuning(
    val rate: Float,
    val pitch: Float,
    val volume: Float,
) {
    companion object {
        /** Documented CLI defaults for `--rate` / `--pitch` / `--volume`. */
        const val DEFAULT = 1.0

        fun from(rate: Double?, pitch: Double?, volume: Double?): TtsSpeakTuning =
            TtsSpeakTuning(
                rate = (rate ?: DEFAULT).toFloat(),
                pitch = (pitch ?: DEFAULT).toFloat(),
                volume = (volume ?: DEFAULT).toFloat(),
            )
    }
}
