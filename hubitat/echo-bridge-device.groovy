/*
 *  Echo Bridge Speaker (child device driver for the "Echo Bridge" app)
 *
 *  One driver for both kinds of child device:
 *    - a single Echo: speak(text) and playMp3(httpsUrl)
 *    - a zone of Echos: speak(text) only, sent as ONE Amazon announcement
 *
 *  Text over 250 characters (up to 750) is split at sentence ends and sent as one request per
 *  chunk, each after the previous one is accepted and roughly finished speaking. On a zone,
 *  every chunk is still ONE announcement to all its Echos (and so plays the chime each time).
 *
 *  Volume and voice arguments of speak() are accepted (the SpeechSynthesis capability declares
 *  them) but not supported: the Echo uses its current volume and Alexa's voice.
 *
 *  Rule Machine: use "Custom Action" on this device, command speak or playMp3, with one string
 *  parameter (e.g. https://media.example.com/sounds/doorbell.mp3).
 *
 *  Copyright (c) 2026 Nathan Maxwell. MIT License (see LICENSE).
 */
import groovy.transform.Field

metadata {
    definition(name: "Echo Bridge Speaker", namespace: "echobridge", author: "Nathan Maxwell",
               importUrl: "https://raw.githubusercontent.com/ndmax/echo-bridge/main/hubitat/echo-bridge-device.groovy") {
        capability "Actuator"
        capability "SpeechSynthesis"

        command "playMp3", [[name: "url*", type: "STRING", description: "Full public HTTPS URL of an MP3 file"]]

        // Outcome of the last command as reported by the bridge, e.g. "/speak accepted".
        // "accepted" means Amazon accepted the request; it cannot confirm the Echo was heard.
        attribute "lastResult", "string"
    }
    preferences {
        input "logEnable", "bool", title: "Enable debug logging", defaultValue: false
    }
}

// alexa-remote2 and Amazon cap one speech request at 250 characters, so longer text is sent
// as several requests, one chunk each.
@Field static final Integer MAX_CHUNK_LENGTH = 250
// Matches the bridge's default RATE_LIMIT_BURST, so a long message never trips the limiter.
@Field static final Integer MAX_CHUNKS = 3
@Field static final Integer MAX_TEXT_LENGTH = 750  // MAX_CHUNK_LENGTH * MAX_CHUNKS
// Whether Amazon queues or interrupts back-to-back speech is unverified, so the next chunk
// waits roughly as long as Alexa takes to say the previous one (~150 words per minute).
@Field static final Integer SPOKEN_CHARS_PER_SECOND = 13
@Field static final Integer CHUNK_GAP_SECONDS = 1
@Field static final Integer MAX_URL_LENGTH = 200

void installed() {
    sendEvent(name: "lastResult", value: "none")
}

// Untyped volume/voice: callers (dashboards, Rule Machine) may pass numbers or strings.
void speak(String text, volume = null, voice = null) {
    if (volume != null || voice) {
        log.warn "${device.displayName}: volume/voice are not supported; using the Echo's current settings"
    }
    String cleaned = text?.trim()
    if (!cleaned) {
        rejectLocally("/speak", "text is empty")
        return
    }
    if (cleaned.length() > MAX_TEXT_LENGTH) {
        rejectLocally("/speak", "text is longer than ${MAX_TEXT_LENGTH} characters")
        return
    }
    // A new message replaces any chunks still waiting from an earlier one.
    unschedule("speakNextChunk")
    List<String> chunks = splitIntoChunks(cleaned.replaceAll(/\s+/, " "))
    if (logEnable) log.debug "${device.displayName}: speak (${cleaned.length()} characters, ${chunks.size()} chunk(s))"
    state.pendingChunks = chunks.drop(1)
    sendChunk(chunks[0])
}

// Runs from runIn; sends the next waiting chunk, if any.
void speakNextChunk() {
    List<String> pending = state.pendingChunks ?: []
    if (!pending) return
    state.pendingChunks = pending.drop(1)
    sendChunk(pending[0])
}

private void sendChunk(String chunk) {
    state.lastChunkLength = chunk.length()
    parent.sendSpeak(device, chunk)
}

// Schedules the next chunk once Amazon accepted the previous one; a failure drops the rest
// (no retries, so a throttled bridge is never hammered).
private void continueChunksAfter(String outcome) {
    List<String> pending = state.pendingChunks ?: []
    if (!pending) return
    if (outcome != "accepted") {
        log.warn "${device.displayName}: dropping ${pending.size()} remaining chunk(s) after a failed request"
        state.pendingChunks = []
        return
    }
    Integer spokenSeconds = Math.ceil((state.lastChunkLength ?: MAX_CHUNK_LENGTH) / SPOKEN_CHARS_PER_SECOND) as Integer
    runIn(spokenSeconds + CHUNK_GAP_SECONDS, "speakNextChunk")
}

// Splits at sentence ends, then at spaces; only a single overlong word is cut mid-word.
private List<String> splitIntoChunks(String text) {
    List<String> chunks = []
    String current = ""
    for (String piece : sentencePieces(text)) {
        String joined = current ? "${current} ${piece}" : piece
        if (joined.length() <= MAX_CHUNK_LENGTH) {
            current = joined
        } else {
            if (current) chunks << current
            current = piece
        }
    }
    if (current) chunks << current
    return chunks
}

// Sentences no longer than one chunk; longer sentences are broken into words or word slices.
private List<String> sentencePieces(String text) {
    List<String> pieces = []
    for (String sentence : text.split(/(?<=[.!?])\s+/)) {
        if (sentence.length() <= MAX_CHUNK_LENGTH) {
            pieces << sentence
            continue
        }
        for (String word : sentence.split(" ")) {
            for (int i = 0; i < word.length(); i += MAX_CHUNK_LENGTH) {
                pieces << word.substring(i, Math.min(i + MAX_CHUNK_LENGTH, word.length()))
            }
        }
    }
    return pieces
}

// The bridge validates the URL fully (HTTPS, allowlisted host, .mp3, no query string).
void playMp3(String url) {
    if (isZone()) {
        rejectLocally("/play", "playMp3 works on single-Echo devices only, not zones")
        return
    }
    String trimmed = url?.trim()
    if (!trimmed?.toLowerCase()?.startsWith("https://") || trimmed.length() > MAX_URL_LENGTH) {
        rejectLocally("/play", "url must be a full https:// URL of at most ${MAX_URL_LENGTH} characters")
        return
    }
    // Do not log the URL itself.
    if (logEnable) log.debug "${device.displayName}: playMp3"
    parent.sendPlay(device, trimmed)
}

// Called by the parent app when the bridge responds.
void bridgeResult(String path, String outcome, String detail) {
    String value = detail ? "${path} ${outcome}: ${detail}" : "${path} ${outcome}"
    sendEvent(name: "lastResult", value: value, descriptionText: "${device.displayName} ${value}")
    if (path == "/speak") continueChunksAfter(outcome)
}

private void rejectLocally(String path, String reason) {
    log.warn "${device.displayName}: ${reason}"
    bridgeResult(path, "rejected", reason)
}

private boolean isZone() {
    return device.getDataValue("isZone") == "true"
}
