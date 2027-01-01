package com.ks.utility.voice

import java.util.Arrays
import kotlin.math.sqrt

/** Currency detected beside a spoken or written amount. */
public enum class Currency(public val code: String) {
    INR("INR"),
    USD("USD"),
    EUR("EUR"),
    GBP("GBP"),
}

/** Normalized amount in exact integer minor units (`paise` / `cents`). */
public data class SpokenAmount(
    public val paise: Long,
    public val currency: Currency?,
)

/** Relative date hint extracted from a spoken or typed phrase. */
public data class RelativeDateHint(
    public val dayOffset: Int,
    public val ambiguous: Boolean,
)

/**
 * Open domain adapter hook (Spec 94 §5) so each app plugs in its own vocabulary hints and
 * transcript post-processor without duplicating core bilingual voice primitives.
 */
public interface VoiceDomainAdapter {
    public val vocabularyHints: List<String> get() = emptyList()

    public fun postProcess(transcript: String): String =
        VoiceNormalizer.filterScriptSafePrompt(transcript, maxChars = 1024)
}

/** Configuration for the 20 ms RMS pause/VAD speech cutter. */
public data class VadConfig(
    public val sampleRateHz: Int = 16_000,
    public val frameMs: Int = 20,
    public val rmsThreshold: Double = 500.0,
    public val minSilenceMs: Int = 240,
    public val minSpeechMs: Int = 80,
)

/** A contiguous detected speech segment in sample indices (`[startSample, endSample)`). */
public data class SpeechSegment(
    public val startSample: Int,
    public val endSample: Int,
    public val peakRms: Double,
)

/** Facade alias matching Rust `SpokenNumberNormalizer` (Spec 94 §5). */
public object SpokenNumberNormalizer {
    public fun normalizeDigits(input: String): String = VoiceNormalizer.normalizeDigits(input)
    public fun parseAmount(input: String): SpokenAmount? = VoiceNormalizer.parseSpokenAmount(input)
    public fun parseAmountPaise(input: String): Long? = VoiceNormalizer.parseSpokenAmountPaise(input)
    public fun parseRelativeDateHint(input: String): RelativeDateHint? = VoiceNormalizer.parseRelativeDateHint(input)
}

/**
 * Shared bilingual (English / Hindi / Hinglish) voice & text primitives (Spec 94 §3 Layer 1).
 * Exact parity with Rust `ks_utility::voice`, verified via `shared/voice-test-vectors.tsv`.
 */
public object VoiceNormalizer {
    private val SECRET_PREFIXES = listOf(
        "sk-", "pk-", "ghp_", "gho_", "ghu_", "ghs_", "ghr_", "github_pat_",
        "akia", "asia", "aiza", "xoxb-", "xoxp-", "xoxa-", "bearer ", "eyj",
        "-----begin ",
    )

    private val SECRET_LABELS = listOf(
        "password=", "password:", "secret=", "secret:", "token=", "token:",
        "apikey=", "api_key=", "otp ", "pin ",
    )

    /** Replaces Devanagari digits (`०`..`९`) with ASCII digits (`0`..`9`). */
    public fun normalizeDigits(input: String): String {
        val out = StringBuilder(input.length)
        for (ch in input) {
            if (ch in '\u0966'..'\u096F') {
                out.append(('0'.code + (ch.code - 0x0966)).toChar())
            } else {
                out.append(ch)
            }
        }
        return out.toString()
    }

    /** Normalizes Devanagari digits, strips ZWJ/ZWNJ, folds nukta variants, and lowercases ASCII. */
    private fun normalizeForMatch(input: String): String {
        val digits = normalizeDigits(input)
        val out = StringBuilder(digits.length)
        for (ch in digits) {
            when (ch) {
                '\u093C', '\u200C', '\u200D' -> {}
                '\u0958' -> out.append('\u0915') // क़ -> क
                '\u0959' -> out.append('\u0916') // ख़ -> ख
                '\u095A' -> out.append('\u0917') // ग़ -> ग
                '\u095B' -> out.append('\u091C') // ज़ -> ज
                '\u095C' -> out.append('\u0921') // ड़ -> ड
                '\u095D' -> out.append('\u0922') // ढ़ -> ढ
                '\u095E' -> out.append('\u092B') // फ़ -> फ
                '\u095F' -> out.append('\u092F') // य़ -> य
                in 'A'..'Z' -> out.append(ch.lowercaseChar())
                else -> out.append(ch)
            }
        }
        return out.toString()
    }

    private fun isWordChar(ch: Char): Boolean =
        ch.isLetter() || ch in '\u0900'..'\u097F'

    private fun tokenize(input: String): List<String> {
        val norm = normalizeForMatch(input)
        val tokens = mutableListOf<String>()
        var i = 0
        while (i < norm.length) {
            val ch = norm[i]
            if (ch == '₹' || ch == '$' || ch == '€' || ch == '£') {
                tokens.add(ch.toString())
                i++
                continue
            }
            if (ch in '0'..'9') {
                val buf = StringBuilder()
                var sawDot = false
                while (i < norm.length) {
                    val c = norm[i]
                    if (c in '0'..'9') {
                        buf.append(c)
                        i++
                    } else if (c == ',' && i + 1 < norm.length && norm[i + 1] in '0'..'9') {
                        i++
                    } else if (c == '.' && !sawDot && i + 1 < norm.length && norm[i + 1] in '0'..'9') {
                        sawDot = true
                        buf.append(c)
                        i++
                    } else {
                        break
                    }
                }
                tokens.add(buf.toString())
                continue
            }
            if (isWordChar(ch)) {
                val buf = StringBuilder()
                while (i < norm.length && isWordChar(norm[i])) {
                    buf.append(norm[i])
                    i++
                }
                tokens.add(buf.toString())
                continue
            }
            i++
        }
        return tokens
    }

    private fun currencyOf(token: String): Currency? = when (token) {
        "₹", "rs", "inr", "rupee", "rupees", "rupaya", "rupaye", "rupay",
        "रुपया", "रुपये", "रुपए", "रुपयो", -> Currency.INR
        "$", "usd", "dollar", "dollars", "डॉलर", "डालर" -> Currency.USD
        "€", "eur", "euro", "euros", "यूरो" -> Currency.EUR
        "£", "gbp", "pound", "pounds", "पाउंड" -> Currency.GBP
        else -> null
    }

    private fun parseNumericPaise(token: String): Long? {
        if (token.isEmpty() || token.any { it !in '0'..'9' && it != '.' }) return null
        val parts = token.split('.')
        if (parts.size > 2 || parts[0].isEmpty()) return null
        val whole = parts[0].toLongOrNull() ?: return null
        var paise = checkedMul(whole, 100L) ?: return null
        if (parts.size == 2) {
            val frac = parts[1]
            val d1 = if (frac.isNotEmpty()) (frac[0] - '0').toLong() else 0L
            val d2 = if (frac.length >= 2) (frac[1] - '0').toLong() else 0L
            val roundUp = frac.length >= 3 && frac[2] >= '5'
            var fracPaise = d1 * 10L + d2
            if (roundUp) fracPaise += 1L
            paise = checkedAdd(paise, fracPaise) ?: return null
        }
        return paise
    }

    private fun checkedAdd(a: Long, b: Long): Long? =
        try {
            Math.addExact(a, b)
        } catch (_: ArithmeticException) {
            null
        }

    private fun checkedMul(a: Long, b: Long): Long? =
        try {
            Math.multiplyExact(a, b)
        } catch (_: ArithmeticException) {
            null
        }

    private fun wordNumber(token: String): Long? = when (token) {
        "zero", "nil", "shunya", "शून्य", "सुन्य" -> 0L
        "one", "ek", "एक" -> 1L
        "two", "do", "दो" -> 2L
        "three", "teen", "तीन" -> 3L
        "four", "char", "chaar", "चार" -> 4L
        "five", "panch", "paanch", "पांच", "पाँच" -> 5L
        "six", "chhe", "che", "chhah", "छह", "छे", "छः" -> 6L
        "seven", "saat", "sat", "सात" -> 7L
        "eight", "aath", "ath", "आठ" -> 8L
        "nine", "nau", "नौ" -> 9L
        "ten", "das", "दस" -> 10L
        "eleven", "gyarah", "ग्यारह" -> 11L
        "twelve", "barah", "बारह" -> 12L
        "thirteen", "terah", "तेरह" -> 13L
        "fourteen", "chaudah", "चौदह" -> 14L
        "fifteen", "pandrah", "पंद्रह", "पन्द्रह" -> 15L
        "sixteen", "solah", "सोलह" -> 16L
        "seventeen", "satrah", "सत्रह" -> 17L
        "eighteen", "atharah", "अठारह" -> 18L
        "nineteen", "unnis", "उन्नीस" -> 19L
        "twenty", "bees", "बीस" -> 20L
        "thirty", "tees", "तीस" -> 30L
        "forty", "chalis", "chaalis", "चालीस" -> 40L
        "fifty", "pachas", "pachaas", "पचास" -> 50L
        "sixty", "saath", "sath", "साठ" -> 60L
        "seventy", "sattar", "सत्तर" -> 70L
        "eighty", "assi", "अस्सी" -> 80L
        "ninety", "nabbe", "नब्बे" -> 90L
        "ikkis", "इक्कीस" -> 21L
        "bais", "बाईस" -> 22L
        "teis", "तेईस" -> 23L
        "chaubis", "चौबीस" -> 24L
        "pachchis", "pachis", "पच्चीस" -> 25L
        "chhabbis", "छब्बीस" -> 26L
        "sattais", "सत्ताईस" -> 27L
        "atthais", "अट्ठाईस", "अठाईस" -> 28L
        "untis", "उनतीस" -> 29L
        "ikatis", "इकतीस" -> 31L
        "battis", "बत्तीस" -> 32L
        "taintis", "तैंतीस" -> 33L
        "chauntis", "चौंतीस" -> 34L
        "paintis", "पैंतीस" -> 35L
        "chhattis", "छत्तीस" -> 36L
        "saintis", "सैंतीस" -> 37L
        "adtis", "अडतीस" -> 38L
        "untalis", "उनतालीस" -> 39L
        "iktalis", "इकतालीस" -> 41L
        "bayalis", "बयालीस" -> 42L
        "taintalis", "तैंतालीस" -> 43L
        "chawalis", "चवालीस" -> 44L
        "paintalis", "पैंतालीस" -> 45L
        "chhiyalis", "छियालीस" -> 46L
        "saintalis", "सैंतालीस" -> 47L
        "adtalis", "अडतालीस" -> 48L
        "unchas", "उनचास" -> 49L
        "ikyawan", "इक्यावन" -> 51L
        "bawan", "बावन" -> 52L
        "tirpan", "तिरपन" -> 53L
        "chauwan", "चौवन" -> 54L
        "pachpan", "पचपन" -> 55L
        "chhappan", "छप्पन" -> 56L
        "sattawan", "सत्तावन" -> 57L
        "atthawan", "अट्ठावन", "अठावन" -> 58L
        "unsath", "उनसठ" -> 59L
        "iksath", "इकसठ" -> 61L
        "basath", "बासठ" -> 62L
        "tirsath", "तिरसठ" -> 63L
        "chaunsath", "चौंसठ" -> 64L
        "painsath", "पैंसठ" -> 65L
        "chhiyasath", "छियासठ" -> 66L
        "sadsath", "सडसठ" -> 67L
        "adsath", "अडसठ" -> 68L
        "unhattar", "उनहत्तर" -> 69L
        "ikahattar", "इकहत्तर" -> 71L
        "bahattar", "बहत्तर" -> 72L
        "tihattar", "तिहत्तर" -> 73L
        "chauhattar", "चौहत्तर" -> 74L
        "pachhattar", "पचहत्तर" -> 75L
        "chhihattar", "छिहत्तर" -> 76L
        "satahattar", "सतहत्तर" -> 77L
        "athahattar", "अठहत्तर" -> 78L
        "unasi", "उनासी" -> 79L
        "ikyasi", "इक्यासी" -> 81L
        "bayasi", "बयासी" -> 82L
        "tirasi", "तिरासी" -> 83L
        "chaurasi", "चौरासी" -> 84L
        "pachasi", "पचासी" -> 85L
        "chhiyasi", "छियासी" -> 86L
        "satasi", "सतासी" -> 87L
        "athasi", "अठासी" -> 88L
        "nawasi", "नवासी" -> 89L
        "ikyanwe", "इक्यानवे" -> 91L
        "banwe", "बानवे" -> 92L
        "tiranwe", "तिरानवे" -> 93L
        "chauranwe", "चौरानवे" -> 94L
        "pachanwe", "पचानवे" -> 95L
        "chhiyanwe", "छियानवे" -> 96L
        "sattanwe", "सत्तानवे" -> 97L
        "atthanwe", "अट्ठानवे", "अठानवे" -> 98L
        "ninyanwe", "निन्यानवे" -> 99L
        else -> null
    }

    private fun scaleWord(token: String, afterNumber: Boolean): Long? = when (token) {
        "hundred", "sau", "सौ" -> 100L
        "thousand", "hazaar", "hazar", "hajar", "हजार" -> 1_000L
        "k" -> if (afterNumber) 1_000L else null
        "lakh", "lakhs", "lac", "lacs", "लाख" -> 100_000L
        "million", "millions" -> 1_000_000L
        "crore", "crores", "cr", "करोड" -> 10_000_000L
        "billion", "billions" -> 1_000_000_000L
        else -> null
    }

    private fun standaloneFractionPaise(token: String): Long? = when (token) {
        "dedh", "derh", "डेढ" -> 150L
        "dhai", "adhaai", "ढाई", "ढाइ", "अढाई" -> 250L
        "adha", "aadha", "half", "आधा", "आधे" -> 50L
        "quarter" -> 25L
        else -> null
    }

    private fun modifierDeltaPaise(token: String): Long? = when (token) {
        "sawa", "sava", "सवा" -> 25L
        "sadhe", "saadhe", "साढे" -> 50L
        "paune", "pauna", "पौने", "पौना" -> -25L
        else -> null
    }

    private fun isConnector(token: String): Boolean = token == "and" || token == "और"

    private fun parseNumberAt(tokens: List<String>, start: Int): Pair<Long, Int>? {
        var i = start
        var total = 0L
        var current = 0L
        var matchedAny = false

        while (i < tokens.size) {
            val tok = tokens[i]

            if (matchedAny && isConnector(tok)) {
                val next = tokens.getOrNull(i + 1)
                if (next != null && (
                        parseNumericPaise(next) != null ||
                            wordNumber(next) != null ||
                            standaloneFractionPaise(next) != null ||
                            modifierDeltaPaise(next) != null
                        )
                ) {
                    i++
                    continue
                }
                break
            }

            val delta = modifierDeltaPaise(tok)
            if (delta != null) {
                val next = tokens.getOrNull(i + 1) ?: return null
                val nextScale = scaleWord(next, false)
                if (nextScale != null) {
                    val base = checkedAdd(100L, delta) ?: return null
                    val scaled = checkedMul(base, nextScale) ?: return null
                    if (nextScale == 100L) {
                        current = checkedAdd(current, scaled) ?: return null
                    } else {
                        total = checkedAdd(total, scaled) ?: return null
                    }
                    i += 2
                    matchedAny = true
                    continue
                }
                val basePaise = parseNumericPaise(next)
                    ?: wordNumber(next)?.let { checkedMul(it, 100L) }
                    ?: break
                val adjusted = checkedAdd(basePaise, delta) ?: return null
                if (adjusted < 0L) break
                current = checkedAdd(current, adjusted) ?: return null
                i += 2
                matchedAny = true
                continue
            }

            val frac = standaloneFractionPaise(tok)
            if (frac != null) {
                current = checkedAdd(current, frac) ?: return null
                i++
                matchedAny = true
                continue
            }

            val num = parseNumericPaise(tok)
            if (num != null) {
                current = checkedAdd(current, num) ?: return null
                i++
                matchedAny = true
                continue
            }

            val word = wordNumber(tok)
            if (word != null) {
                val scaled = checkedMul(word, 100L) ?: return null
                current = checkedAdd(current, scaled) ?: return null
                i++
                matchedAny = true
                continue
            }

            val scale = scaleWord(tok, matchedAny)
            if (scale != null) {
                val base = if (current == 0L) {
                    if (matchedAny) break
                    100L
                } else {
                    current
                }
                val scaled = checkedMul(base, scale) ?: return null
                if (scale == 100L) {
                    current = scaled
                } else {
                    total = checkedAdd(total, scaled) ?: return null
                    current = 0L
                }
                i++
                matchedAny = true
                continue
            }

            break
        }

        if (!matchedAny) return null
        val finalPaise = checkedAdd(total, current) ?: return null
        return finalPaise to i
    }

    /** Parses the first spoken or written amount (and optional currency) from EN/HI/Hinglish text. */
    public fun parseSpokenAmount(input: String): SpokenAmount? {
        val tokens = tokenize(input)
        var i = 0
        while (i < tokens.size) {
            val parsed = parseNumberAt(tokens, i)
            if (parsed != null) {
                val (paise, end) = parsed
                val before = if (i > 0) currencyOf(tokens[i - 1]) else null
                val after = tokens.getOrNull(end)?.let(::currencyOf)
                return SpokenAmount(paise = paise, currency = before ?: after)
            }
            i++
        }
        return null
    }

    /** Convenience helper returning just the exact integer paise value, or `null`. */
    public fun parseSpokenAmountPaise(input: String): Long? = parseSpokenAmount(input)?.paise

    /** Detects a relative date hint (`आज`/`today`, `कल`/`kal`, `yesterday`, `tomorrow`, `परसों`, etc.). */
    public fun parseRelativeDateHint(input: String): RelativeDateHint? {
        val tokens = tokenize(input)
        if (tokens.isEmpty()) return null

        for (i in 0..tokens.size - 3) {
            val a = tokens[i]
            val b = tokens[i + 1]
            val c = tokens[i + 2]
            if (a == "day" && b == "before" && c == "yesterday") {
                return RelativeDateHint(dayOffset = -2, ambiguous = false)
            }
            if (a == "day" && b == "after" && c == "tomorrow") {
                return RelativeDateHint(dayOffset = 2, ambiguous = false)
            }
            if ((a == "आने" || a == "aane") && (b == "वाला" || b == "वाले" || b == "wala" || b == "wale")) {
                if (c == "कल" || c == "kal") return RelativeDateHint(dayOffset = 1, ambiguous = false)
                if (c == "परसों" || c == "परसो" || c == "parso" || c == "parson") {
                    return RelativeDateHint(dayOffset = 2, ambiguous = false)
                }
            }
        }
        for (i in 0..tokens.size - 2) {
            val a = tokens[i]
            val b = tokens[i + 1]
            if (a in setOf("बीता", "बीते", "beeta", "beete", "pichla", "pichle")) {
                if (b == "कल" || b == "kal") return RelativeDateHint(dayOffset = -1, ambiguous = false)
                if (b == "परसों" || b == "परसो" || b == "parso" || b == "parson") {
                    return RelativeDateHint(dayOffset = -2, ambiguous = false)
                }
            }
        }

        for (tok in tokens) {
            when (tok) {
                "today", "aaj", "आज" -> return RelativeDateHint(dayOffset = 0, ambiguous = false)
                "yesterday" -> return RelativeDateHint(dayOffset = -1, ambiguous = false)
                "tomorrow" -> return RelativeDateHint(dayOffset = 1, ambiguous = false)
                "कल", "kal" -> return RelativeDateHint(dayOffset = -1, ambiguous = true)
                "परसों", "परसो", "parso", "parson" -> return RelativeDateHint(dayOffset = -2, ambiguous = true)
            }
        }
        return null
    }

    /** Zeroizes a `ShortArray` PCM audio buffer in place. */
    public fun zeroizePcm(buf: ShortArray) {
        Arrays.fill(buf, 0.toShort())
    }

    /** Zeroizes a `ByteArray` PCM audio buffer in place. */
    public fun zeroizePcm(buf: ByteArray) {
        Arrays.fill(buf, 0.toByte())
    }

    /** Zeroizes a `FloatArray` PCM audio buffer in place. */
    public fun zeroizePcm(buf: FloatArray) {
        Arrays.fill(buf, 0f)
    }

    private fun asciiLower(input: String): String {
        val out = StringBuilder(input.length)
        for (ch in input) {
            out.append(if (ch in 'A'..'Z') ch.lowercaseChar() else ch)
        }
        return out.toString()
    }

    private fun looksLikeSecret(raw: String, trimmed: String): Boolean {
        val lower = asciiLower(trimmed)
        if (SECRET_PREFIXES.any { lower.startsWith(it) }) return true
        if (SECRET_LABELS.any { lower.startsWith(it) }) return true
        if (raw.contains('@') || lower.contains("://") || lower.contains("?token=")) return true

        val normDigits = normalizeDigits(trimmed)
        val digitCount = normDigits.count { it in '0'..'9' }
        val onlyDigitSep = normDigits.isNotEmpty() &&
            normDigits.all { it in '0'..'9' || it == '-' || it == ' ' || it == '+' || it == '(' || it == ')' }
        return digitCount >= 9 && (onlyDigitSep || digitCount >= 12)
    }

    private fun isKeepEdgeChar(ch: Char): Boolean =
        ch.isLetterOrDigit() || ch in '\u0900'..'\u097F'

    /** Normalizes a single learnt-dictionary entry, returning `null` if empty or secret-like. */
    public fun normalizeLearntWord(raw: String): String? {
        val rawTrimmed = raw.trim()
        if (rawTrimmed.isEmpty()) return null
        if (looksLikeSecret(rawTrimmed, rawTrimmed)) return null
        val stripped = rawTrimmed.trim { !isKeepEdgeChar(it) }
        if (stripped.isEmpty()) return null
        val collapsed = stripped.split(Regex("\\s+")).joinToString(" ")
        val normalized = asciiLower(collapsed)
        if (looksLikeSecret(rawTrimmed, normalized)) return null
        return normalized
    }

    /** Normalizes, secret-redacts, and deduplicates learnt dictionary words (first-seen order). */
    public fun normalizeLearntWords(words: Iterable<String>, maxWords: Int = 512): List<String> {
        val seen = LinkedHashSet<String>()
        for (raw in words) {
            if (seen.size >= maxWords) break
            val clean = normalizeLearntWord(raw) ?: continue
            seen.add(clean)
        }
        return seen.toList()
    }

    /** Computes root-mean-square energy of a `ShortArray` PCM frame. */
    public fun frameRms(frame: ShortArray, start: Int = 0, end: Int = frame.size): Double {
        val len = end - start
        if (len <= 0) return 0.0
        var sumSq = 0.0
        for (i in start until end) {
            val v = frame[i].toDouble()
            sumSq += v * v
        }
        return sqrt(sumSq / len.toDouble())
    }

    /** Splits mono 16-bit PCM audio into speech segments using a 20 ms RMS energy threshold. */
    public fun cutSpeechSegments(samples: ShortArray, config: VadConfig = VadConfig()): List<SpeechSegment> {
        if (samples.isEmpty() || config.sampleRateHz <= 0 || config.frameMs <= 0) return emptyList()
        val frameLen = ((config.sampleRateHz.toLong() * config.frameMs.toLong()) / 1000L).coerceAtLeast(1L).toInt()
        val minSilenceFrames = ((config.minSilenceMs + config.frameMs - 1) / config.frameMs).coerceAtLeast(1)
        val minSpeechSamples = ((config.sampleRateHz.toLong() * config.minSpeechMs.toLong()) / 1000L).toInt()

        val segments = mutableListOf<SpeechSegment>()
        var inSpeech = false
        var segStart = 0
        var lastVoiceEnd = 0
        var silenceFrames = 0
        var peakRms = 0.0

        var offset = 0
        while (offset < samples.size) {
            val end = (offset + frameLen).coerceAtMost(samples.size)
            val rms = frameRms(samples, offset, end)
            if (rms >= config.rmsThreshold) {
                if (!inSpeech) {
                    inSpeech = true
                    segStart = offset
                    peakRms = rms
                } else if (rms > peakRms) {
                    peakRms = rms
                }
                lastVoiceEnd = end
                silenceFrames = 0
            } else if (inSpeech) {
                silenceFrames++
                if (silenceFrames >= minSilenceFrames) {
                    if (lastVoiceEnd - segStart >= minSpeechSamples) {
                        segments.add(SpeechSegment(startSample = segStart, endSample = lastVoiceEnd, peakRms = peakRms))
                    }
                    inSpeech = false
                    silenceFrames = 0
                    peakRms = 0.0
                }
            }
            offset = end
        }

        if (inSpeech && lastVoiceEnd - segStart >= minSpeechSamples) {
            segments.add(SpeechSegment(startSample = segStart, endSample = lastVoiceEnd, peakRms = peakRms))
        }
        return segments
    }

    /**
     * Script-safe EN/HI/Hinglish prompt filter: keeps printable ASCII, Devanagari (`U+0900..U+097F`),
     * and currency symbols (`₹`, `$`, `€`, `£`), strips control chars, zero-width joiners, and bidi
     * overrides, collapses whitespace, and caps output to `maxChars`.
     */
    public fun filterScriptSafePrompt(input: String, maxChars: Int = 1024): String {
        val out = StringBuilder(minOf(input.length, maxChars.coerceAtLeast(0)))
        var prevSpace = true
        var count = 0
        for (ch in input) {
            val code = ch.code
            if (code in 0x200B..0x200F || code in 0x202A..0x202E || code in 0x2060..0x206F || code == 0xFEFF) {
                continue
            }
            if (ch.isWhitespace()) {
                if (!prevSpace && count < maxChars) {
                    out.append(' ')
                    prevSpace = true
                    count++
                }
                continue
            }
            val allowed = (code < 0x80 && code >= 0x20 && code != 0x7F) ||
                code in 0x0900..0x097F ||
                ch == '₹' || ch == '$' || ch == '€' || ch == '£'
            if (allowed) {
                if (count >= maxChars) break
                out.append(ch)
                prevSpace = false
                count++
            }
        }
        if (out.isNotEmpty() && out[out.length - 1] == ' ') {
            out.deleteCharAt(out.length - 1)
        }
        return out.toString()
    }
}
