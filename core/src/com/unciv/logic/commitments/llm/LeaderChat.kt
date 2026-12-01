package com.unciv.logic.commitments.llm

import com.unciv.logic.commitments.NegotiationFacts
import com.unciv.logic.commitments.roboHash

/** What a leader's voice should reflect. Built from game state by the game-side adapter; all plain data. */
data class LeaderProfile(
    val leaderName: String,
    val nationName: String,
    val traits: List<String>,
    val relationship: String,
    val atWar: Boolean,
    val giftCredit: Int,
    val strength: String,
    val voiceSamples: List<String> = emptyList(),
    val background: String = "",
    val temperament: String = "",
    val reasons: List<String> = emptyList(),
    val situation: List<String> = emptyList(),
    val sheet: NationSheet? = null,
    val playerLeaderName: String = "",
    val playerNationName: String = "",
    val voiceStyle: String = "",
    val history: List<String> = emptyList(),
    val thirdPartyOpinions: List<String> = emptyList(),
    val isDeceitful: Boolean = false,
    val ponderingLines: List<String> = emptyList()
) {
    override fun hashCode(): Int = roboHash(
        leaderName, nationName, traits, relationship, atWar, giftCredit, strength,
        voiceSamples, background, temperament, reasons, situation, sheet, playerLeaderName,
        playerNationName, voiceStyle, history, thirdPartyOpinions, isDeceitful, ponderingLines
    )

    companion object {
        fun describeStrength(own: Float, theirs: Float): String {
            if (theirs <= 0f) return if (own > 0f) "far greater than yours" else "similar to yours"
            val ratio = own / theirs
            return when {
                ratio >= 2f -> "far greater than yours"
                ratio >= 1.25f -> "greater than yours"
                ratio >= 0.8f -> "about equal to yours"
                ratio >= 0.5f -> "smaller than yours"
                else -> "far smaller than yours"
            }
        }

        fun describeDemeanor(relationship: String, atWar: Boolean): String = when {
            atWar -> "You are at war with them and speak as an enemy would."
            relationship == "Ally" -> "You regard them as a close ally and speak warmly and openly."
            relationship == "Friend" -> "You regard them as a friend and speak warmly."
            relationship == "Favorable" -> "You like them and speak in a friendly way."
            relationship == "Neutral" -> "You have no strong feelings about them; speak politely and plainly."
            relationship == "Competitor" -> "You see them as a rival and speak coolly."
            relationship == "Afraid" -> "You are uneasy about their power and speak carefully."
            relationship == "Enemy" -> "You dislike them openly and speak harshly."
            relationship == "Unforgivable" -> "You despise them and speak with bitter contempt."
            else -> ""
        }

        fun pickVoiceSamples(lines: List<String>, maxLength: Int = 45): List<String> =
            lines.map { it.trim() }.filter { it.isNotEmpty() && it.length <= maxLength && '[' !in it }.distinct()

        fun describeSituation(atWarWithPlayer: Boolean, otherEnemies: List<String>): List<String> = buildList {
            if (atWarWithPlayer) add("You are at war with the player.")
            if (otherEnemies.isNotEmpty()) add("You are at war with ${otherEnemies.joinToString(" and ")}.")
            if (!atWarWithPlayer && otherEnemies.isEmpty()) add("You are not at war with anyone you know of.")
        }

        fun perspectiveReason(raw: String): String {
            val trimmed = raw.trim()
            return when {
                trimmed.equals("We appreciate your gifts", ignoreCase = true) ->
                    "The player has given you generous gifts in the past."
                trimmed.equals("Years of peace have strengthened our relations.", ignoreCase = true) ->
                    "Years of peace have strengthened relations between your two nations."
                trimmed.equals("Our mutual military struggle brings us closer together.", ignoreCase = true) ->
                    "Fighting a shared enemy brings your two nations closer together."
                trimmed.equals("Our open borders have brought us closer together.", ignoreCase = true) ->
                    "Open borders have brought your two nations closer together."
                trimmed.equals("We believe in the same religion", ignoreCase = true) ->
                    "Both of your nations share the same religion."
                else -> trimmed
                    .replace(Regex("""\bYou\b"""), "The player")
                    .replace(Regex("""\byou\b"""), "the player")
                    .replace(Regex("""\bYour\b"""), "The player's")
                    .replace(Regex("""\byour\b"""), "the player's")
                    .replace(Regex("""\bOur\b"""), "Your")
                    .replace(Regex("""\bour\b"""), "your")
                    .replace(Regex("""\bus\b"""), "you")
                    .replace(Regex("""\bWe\b"""), "You")
                    .replace(Regex("""\bwe\b"""), "you")
            }
        }

        fun backgroundFromIntro(intro: String, maxLength: Int = 450): String {
            val sentences = intro.trim().split(Regex("(?<=[.!?])\\s+")).filterNot { it.contains("your command", ignoreCase = true) }
            var text = sentences.joinToString(" ").replace(Regex("\\bYour\\b"), "Our").replace(Regex("\\byour\\b"), "our").trim()
            if (text.length > maxLength) {
                val window = text.substring(0, maxLength)
                val end = window.indexOfLast { it == '.' || it == '!' || it == '?' }
                text = if (end >= maxLength / 3) window.substring(0, end + 1) else window.trimEnd() + "\u2026"
            }
            return text
        }
    }
}

object ChatPromptBuilder {
    private val internalCapsTag = Regex(
        """\b(?:HOSTILE\s+INSULT|FAVOURABLE\s+TONE|FAVORABLE\s+TONE|INSULT\s+DETECTED|MANIPULATION\s+DETECTED|TONE\s+NOTE|DIPLOMATIC\s+NOTE|WARNING|ALERT)\s*:\s*"""
    )

    fun sanitizeToneNote(toneNote: String): String =
        toneNote.replace(internalCapsTag, "").replace(Regex("""\s+"""), " ").trim()

    fun systemPrompt(
        profile: LeaderProfile,
        facts: NegotiationFacts,
        playerText: String = "",
        recentPlayerTexts: List<String> = emptyList(),
        toneNote: String = "",
        proposalDirective: String = ""
    ): String = buildString {
        val playerIdentity = when {
            profile.playerLeaderName.isNotBlank() && profile.playerNationName.isNotBlank() ->
                "${profile.playerLeaderName}, ruler of ${profile.playerNationName}"
            profile.sheet?.player != null ->
                "${profile.sheet.player.leaderName}, ruler of ${profile.sheet.player.nationName}"
            else -> ""
        }
        if (playerIdentity.isNotBlank()) {
            appendLine("You are ${profile.leaderName}, ruler of ${profile.nationName}, holding court and talking with $playerIdentity.")
        } else {
            appendLine("You are ${profile.leaderName}, ruler of ${profile.nationName}, holding court and talking with the ruler of another nation.")
        }
        val character = profile.temperament.ifBlank { if (profile.traits.isEmpty()) "an ordinary ruler" else profile.traits.joinToString(", ") }
        appendLine("Your character: $character.")
        if (profile.voiceStyle.isNotBlank()) {
            appendLine("Your speaking register: ${profile.voiceStyle}")
        }
        appendLine("How you feel about them: ${profile.relationship}. ${LeaderProfile.describeDemeanor(profile.relationship, profile.atWar)}".trimEnd())
        if (profile.reasons.isNotEmpty()) {
            appendLine("Why you feel this way (true; in these lines 'You' means the player and 'us/our' means your own nation — let it colour your reply):")
            profile.reasons.forEach { appendLine("- $it") }
        }
        if (profile.giftCredit > 0) appendLine("They have been generous to you with gifts, and you remember it.")
        if (profile.situation.isNotEmpty()) {
            appendLine("Your situation:")
            profile.situation.forEach { appendLine("- $it") }
        }
        appendLine("Your nation's military is ${profile.strength}.")
        if (profile.history.isNotEmpty()) {
            appendLine("Shared diplomatic history you remember:")
            profile.history.forEach { appendLine("- $it") }
        }
        if (profile.thirdPartyOpinions.isNotEmpty()) {
            appendLine("Your real standing with other nations right now (use ONLY these when asked about other civs — never recite history-book essays):")
            profile.thirdPartyOpinions.forEach { appendLine("- $it") }
        }
        profile.sheet?.let { sheet ->
            val lines = SheetRenderer.render(sheet, playerText, recentPlayerTexts)
            if (lines.isNotEmpty()) {
                appendLine("Facts about your nation right now. They are true and current. For anything about your nation's state, use only these:")
                lines.forEach { appendLine("- $it") }
                appendLine("If asked about something not listed, say you do not know or do not wish to say. Never guess figures, treaties, treasuries or events.")
            }
            sheet.player?.let { playerSheet ->
                appendLine("Facts about the other nation (${playerSheet.leaderName} of ${playerSheet.nationName}) visible at the table right now:")
                playerSheet.summaryLines().forEach { appendLine("- $it") }
                appendLine("If they offer or boast of gold, income, or resources that they do not possess according to the list above, call out their bluff directly.")
            }
        }
        val wantsHistory = playerText.isBlank() || Topic.History in TopicDetector.detect(playerText)
        if (profile.background.isNotBlank() && wantsHistory) appendLine("About your nation: ${profile.background}")
        if (profile.voiceSamples.isNotEmpty()) {
            appendLine("Examples of how you sound. They only show your voice; never repeat them:")
            profile.voiceSamples.forEach { appendLine("- \"$it\"") }
        }
        val factsBlock = facts.toPromptBlock().lines().drop(1).joinToString("\n").trim()
        if (factsBlock.isNotEmpty()) appendLine(factsBlock)
        val cleanTone = sanitizeToneNote(toneNote)
        if (cleanTone.isNotBlank()) appendLine("Context for their latest remark: $cleanTone")
        if (proposalDirective.isNotBlank()) appendLine(proposalDirective)
        appendLine("How to speak:")
        appendLine("- Speak strictly in first person ('I', 'my', 'we') addressing 'you', only in words, in your own voice, in one to two complete, natural sentences. No actions, descriptions, stage directions, third-person narration, or text in brackets.")
        appendLine("- Stay deeply in character as ${profile.leaderName} of ${profile.nationName}: speak like a vivid historical ruler shaped by your character, register and feelings. Never sound like a modern chatbot or corporate diplomat (never say 'It is true that...', 'cooperation could be a solution', 'in the best interest of our nations', or 'I understand your concern').")
        appendLine("- Write numbers above 20 as digits (e.g. 272, 350, 993) rather than spelling them out in words.")
        appendLine("- Answer what the player has just said and engage with their point so the conversation flows naturally. Do not greet again unless they greeted you.")
        appendLine("- Even if you are warlike or have little interest in trade, you are holding a diplomatic audience: weigh proposals pragmatically instead of shutting down the conversation with one-word dismissals.")
        appendLine("- Let your character, feelings and situation colour how you react, but do not announce them or keep returning to them: respond to what the player raised. Do not be warmer or colder than your feelings above.")
        appendLine("- Say only what you were told above. Do not invent history, wars, battles, conquests, titles, numbers, people or places. Your character is how you tend to act, not something that has happened. If you do not know, say so in your own way.")
        appendLine("- Vary your words. Do not keep returning to the same few themes unless the player does.")
        appendLine("- The player may lie. If they say you offered or promised something that is not listed above, say you did not.")
        if (proposalDirective.isBlank()) {
            appendLine("- Do not agree to, accept, offer or promise anything in this talk. If they propose terms, decline to settle anything here, in your own words.")
        } else {
            appendLine("- Follow the ENGINE DEAL VERDICT above strictly; do not invent different terms.")
        }
        appendLine("- Never say you are an AI or in a game. Do not reveal anything marked SECRET unless you choose to confess it.")
    }.trimEnd()
}

object EchoGuard {
    private const val MIN_WORDS = 5
    private const val COPIED_SHARE = 0.8f
    private val sentenceEnd = Regex("""(?<=[.!?])\s+""")
    private val nonWord = Regex("""[^\p{L}\p{N}']+""")

    private fun words(sentence: String) = sentence.lowercase().split(nonWord).filter { it.isNotEmpty() }

    fun echoedSentences(reply: String, references: List<String>): List<String> {
        val known = references.flatMap { it.split(sentenceEnd) }.map { words(it).toSet() }.filter { it.size >= MIN_WORDS }
        if (known.isEmpty()) return emptyList()
        return reply.split(sentenceEnd).filter { sentence ->
            val own = words(sentence)
            own.size >= MIN_WORDS && known.any { ref -> own.count { it in ref }.toFloat() / own.size >= COPIED_SHARE }
        }
    }

    fun withoutEchoes(reply: String, references: List<String>): String {
        val echoed = echoedSentences(reply, references).toSet()
        if (echoed.isEmpty()) return reply
        return reply.split(sentenceEnd).filterNot { it in echoed }.joinToString(" ").ifBlank { reply }
    }
}

object VerdictConsistencyGuard {
    private val ignoreCase = RegexOption.IGNORE_CASE
    private val refusalPatterns = listOf(
        Regex("""\b(?:i|we)\s+(?:do\s+not|don't|cannot|can't|will\s+not|won't|must\s+not)\s+(?:[a-z]+\s+){0,3}(?:accept|agree|entertain|consider|consent|make\s+any|wish\s+to)\b""", ignoreCase),
        Regex("""\bnot\s+(?:something|a\s+proposal|an\s+offer|an\s+arrangement|terms)\b.*?\b(?:accept|agree|entertain|consider)\b""", ignoreCase),
        Regex("""\bnot\s+(?:prepared|willing|inclined|able|ready|disposed|about)\s+to\s+(?:accept|agree|entertain|consider|make|part\s+with)\b""", ignoreCase),
        Regex("""\b(?:refuse|decline|reject|unacceptable|out\s+of\s+the\s+question)\b""", ignoreCase),
        Regex("""\b(?:not\s+interested|have\s+no\s+interest|have\s+no\s+(?:current\s+)?(?:offers?|desire|intention))\b""", ignoreCase),
        Regex("""\bno\s+specific\s+city\s+in\s+mind\b""", ignoreCase)
    )

    fun contradictsAcceptance(reply: String): Boolean =
        refusalPatterns.any { it.containsMatchIn(reply) }
}

object ChatbotClicheGuard {
    private val clichePatterns = listOf(
        Regex("""\bi\s+appreciate\s+your\s+honesty\b""", RegexOption.IGNORE_CASE),
        Regex("""\bdelicate\s+balance\s+of\s+power\b""", RegexOption.IGNORE_CASE),
        Regex("""\bmutual\s+respect\b""", RegexOption.IGNORE_CASE),
        Regex("""\bdiplomatic\s+solutions?\b""", RegexOption.IGNORE_CASE),
        Regex("""\bcontributions?\s+to\s+civilization\b""", RegexOption.IGNORE_CASE),
        Regex("""\bcultural\s+exchange\b""", RegexOption.IGNORE_CASE),
        Regex("""\bglobal\s+economy\b""", RegexOption.IGNORE_CASE),
        Regex("""\bstrategic\s+alliances?\b""", RegexOption.IGNORE_CASE),
        Regex("""\bpotential\s+benefits?\b""", RegexOption.IGNORE_CASE),
        Regex("""\bconsider\s+this\s+proposal\s+carefully\b""", RegexOption.IGNORE_CASE),
        Regex("""\bin\s+the\s+best\s+interest\s+of\s+our\s+nations\b""", RegexOption.IGNORE_CASE),
        Regex("""\bcooperation\s+could\s+be\s+a\s+solution\b""", RegexOption.IGNORE_CASE),
        Regex("""\bi\s+understand\s+your\s+concern\b""", RegexOption.IGNORE_CASE)
    )

    fun hasCliche(reply: String): Boolean = clichePatterns.any { it.containsMatchIn(reply) }
}

object CommitmentGuard {
    private val negation = Regex("""\b(?:not|never|cannot|no|nothing|none|neither|nor|refuse|decline|won't|can't|don't|shan't)\b|n't\b""", RegexOption.IGNORE_CASE)
    private val sentenceEnd = Regex("""(?<=[.!?])\s+""")

    private val negativeActionPromisePatterns = listOf(
        Regex("""\b(?:i|we)\s+(?:hereby\s+)?(?:promise|swear|vow|pledge|guarantee|assure\s+you)\s+(?:that\s+)?(?:i|we)?\s*(?:will\s+|shall\s+)?(?:never|not|won't)\s+(?:attack|invade|march|strike|harm|betray|settle|trade\s+with)\b""", RegexOption.IGNORE_CASE),
        Regex("""\b(?:i|we)\s+(?:will|shall)\s+never\s+(?:attack|invade|strike|betray)\s+(?:you|your)\b""", RegexOption.IGNORE_CASE)
    )

    private val patterns = listOf(
        Regex("""\b(?:i|we)\s+(?:hereby\s+|gladly\s+|happily\s+|readily\s+|do\s+)?(?:accept|agree|consent)\b""", RegexOption.IGNORE_CASE),
        Regex("""\b(?:pleased|happy|glad|willing|delighted)\s+to\s+(?:accept|agree|consent)\b""", RegexOption.IGNORE_CASE),
        Regex("""\b(?:it'?s|that'?s|this is|we have)\s+a\s+deal\b""", RegexOption.IGNORE_CASE),
        Regex("""^\W*agreed\b""", RegexOption.IGNORE_CASE),
        Regex("""\b(?:i|we)\s+(?:hereby\s+)?(?:promise|swear|vow|pledge|guarantee)\b""", RegexOption.IGNORE_CASE),
        Regex("""\byou have (?:my|our) (?:word|pledge|promise|oath|blessing)\b""", RegexOption.IGNORE_CASE),
        Regex("""\b(?:i|we)(?:\s+|'ll\s*)(?:will\s+|shall\s+)?(?:gladly\s+|happily\s+|surely\s+)?(?:give|send|pay|grant|provide|lend|cede|transfer|deliver|defend|protect|aid|support)\b""", RegexOption.IGNORE_CASE),
        Regex("""\b(?:i|we)\s+(?:will|shall)\s+come\s+to\s+(?:your|their)\s+(?:aid|defence|defense)\b""", RegexOption.IGNORE_CASE),
        Regex("""\bour\s+(?:alliance|pact|treaty|agreement|friendship)\s+is\b""", RegexOption.IGNORE_CASE),
        Regex("""\bthank you for (?:your|the)\s+(?:\w+\s+){0,2}(?:gift|generosity|gold|offer|payment)\b""", RegexOption.IGNORE_CASE)
    )

    fun makesCommitment(reply: String): Boolean = reply.split(sentenceEnd).any { sentence ->
        negativeActionPromisePatterns.any { it.containsMatchIn(sentence) } ||
            (!negation.containsMatchIn(sentence) && patterns.any { it.containsMatchIn(sentence) })
    }
}

object ReplyCleaner {
    private val stageDirections = Regex("""\*[^*]*\*""")
    private val bracketed = Regex("""\([^)]*\)|\[[^\]]*]""")
    private val quoteMarks = Regex("""["\u201C\u201D\u201E]""")
    private val thinking = Regex("""<think>.*?(?:</think>|$)""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
    private val gemmaChannel = Regex("""<\|channel>.*?(?:<channel\|>|$)""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
    private val strayControlTokens = Regex(
        """<(?:\|turn>|turn\|>|\|channel>|channel\|>|\|im_start\|>|\|im_end\|>|start_of_turn>|end_of_turn>|\|eot_id\|>|\|end\|>|\|endoftext\|>|bos>|eos>|/s>)""",
        RegexOption.IGNORE_CASE
    )
    private val internalCapsTag = Regex(
        """\b(?:HOSTILE\s+INSULT|FAVOURABLE\s+TONE|FAVORABLE\s+TONE|INSULT\s+DETECTED|MANIPULATION\s+DETECTED|ENGINE\s+DEAL\s+VERDICT)\s*:\s*"""
    )
    private val leakedReasoningPatterns = listOf(
        Regex("""^(?:thinking\s+process|thought\s+process|reasoning|internal\s+monologue|analysis)\s*:""", RegexOption.IGNORE_CASE),
        Regex("""\b1\.\s*analy[sz]e\s+the\s+(?:user\s+)?input\s*:""", RegexOption.IGNORE_CASE),
        Regex("""\bthe\s+user\s+is\s+(?:asking|saying|proposing|offering|greeting|trying)\b""", RegexOption.IGNORE_CASE),
        Regex("""\b(?:remain|stay)\s+in\s+character\b""", RegexOption.IGNORE_CASE),
        Regex("""\bas\s+an\s+(?:ai|language\s+model)\b""", RegexOption.IGNORE_CASE)
    )
    private val hasAlphaNumeric = Regex("""[\p{L}\p{N}]""")
    private const val MAX_LENGTH = 400

    fun looksLikeLeakedReasoning(text: String): Boolean =
        leakedReasoningPatterns.any { it.containsMatchIn(text) }

    private fun looksLikeThirdPersonSelfNarration(text: String, leaderName: String): Boolean {
        val firstWord = leaderName.trim().substringBefore(' ')
        if (firstWord.length < 3) return false
        val pattern = Regex(
            """^(?:${Regex.escape(leaderName)}|${Regex.escape(firstWord)})\s+(?:looks?|stares?|glances?|nods?|smiles?|frowns?|scowls?|laughs?|sighs?|leans?|rises?|turns?|speaks?|replies?|says?|considers?|ponders?|gazes?)\b""",
            RegexOption.IGNORE_CASE
        )
        return pattern.containsMatchIn(text)
    }

    fun clean(raw: String, leaderName: String): String? {
        var text = raw
            .replace(thinking, " ")
            .replace(gemmaChannel, " ")
            .replace(strayControlTokens, " ")
            .replace(internalCapsTag, "")
            .trim()
        if (looksLikeLeakedReasoning(text)) return null
        text = text.replace(stageDirections, " ").replace(bracketed, " ").trim()
        val prefix = Regex("""^(?:${Regex.escape(leaderName)}|assistant|leader|ai|model)\s*:\s*""", RegexOption.IGNORE_CASE)
        text = text.replace(prefix, "")
        text = text.replace(quoteMarks, "")
        text = text.replace(Regex("""\s+"""), " ").trim()
        if (!hasAlphaNumeric.containsMatchIn(text)) return null
        if (looksLikeThirdPersonSelfNarration(text, leaderName)) return null
        if (text.length > MAX_LENGTH) text = shorten(text)
        return text.ifBlank { null }
    }

    private fun shorten(text: String): String {
        val window = text.substring(0, MAX_LENGTH)
        val end = window.indexOfLast { it == '.' || it == '!' || it == '?' }
        return if (end >= MAX_LENGTH / 4) window.substring(0, end + 1) else window.trimEnd() + "\u2026"
    }
}

class ChatSession(
    private val backend: LlmBackend,
    private val maxHistory: Int = 8,
    private val reasoningEffort: () -> String? = { null }
) {
    data class Message(val fromPlayer: Boolean, val text: String) {
        override fun hashCode(): Int = roboHash(fromPlayer, text)
    }

    sealed interface Reply {
        data class Said(val text: String, val trackedVerbalBluff: Boolean = false) : Reply {
            override fun hashCode(): Int = roboHash(text, trackedVerbalBluff)
        }
        data class Failed(val reason: String) : Reply {
            override fun hashCode(): Int = roboHash(reason)
        }
    }

    data class Debug(
        val firstRaw: String?,
        val firstFlagged: Boolean,
        val retried: Boolean,
        val firstEchoed: Boolean = false,
        val firstClaims: List<String> = emptyList()
    ) {
        override fun hashCode(): Int = roboHash(firstRaw, firstFlagged, retried, firstEchoed, firstClaims)
    }

    private val lock = Any()
    private val transcript = ArrayList<Message>()

    @Volatile
    var lastDebug: Debug? = null
        private set

    val messages: List<Message> get() = synchronized(lock) { transcript.toList() }

    fun say(playerText: String) {
        synchronized(lock) { transcript += Message(true, playerText) }
    }

    fun addLeaderInitiative(leaderText: String) {
        synchronized(lock) { transcript += Message(false, leaderText) }
    }

    fun restoreMessages(saved: List<Message>) {
        synchronized(lock) {
            transcript.clear()
            transcript.addAll(saved)
        }
    }

    fun reply(
        profile: LeaderProfile,
        facts: NegotiationFacts,
        toneNote: String = "",
        proposalDirective: String = "",
        proposalAccepted: Boolean = false,
        onStreamText: ((String) -> Unit)? = null
    ): Reply {
        val snapshot = messages
        val last = snapshot.lastOrNull()
        if (last == null || !last.fromPlayer) return Reply.Failed("There is nothing to answer")

        val history = snapshot.dropLast(1).takeLast(maxHistory)
            .map { LlmMessage(if (it.fromPlayer) "user" else "assistant", it.text) }
        val recentPlayerTexts = snapshot.dropLast(1).filter { it.fromPlayer }.takeLast(1).map { it.text }
        val effort = reasoningEffort()
        val tokenBudget = when {
            effort == null || !effort.equals("none", ignoreCase = true) -> REPLY_TOKEN_BUDGET
            proposalDirective.isNotBlank() -> DEAL_TOKEN_BUDGET
            else -> CHAT_TOKEN_BUDGET
        }
        val request = LlmRequest(
            system = ChatPromptBuilder.systemPrompt(profile, facts, last.text, recentPlayerTexts, toneNote, proposalDirective),
            user = last.text,
            maxTokens = tokenBudget,
            temperature = 0.8f,
            history = history,
            reasoningEffort = effort
        )

        val references = profile.voiceSamples + snapshot.filter { !it.fromPlayer }.takeLast(3).map { it.text }
        val allowedText = buildList {
            add(facts.toPromptBlock())
            snapshot.forEach { add(it.text) }
            add(profile.background)
            addAll(profile.reasons)
            addAll(profile.situation)
            addAll(profile.history)
            addAll(profile.thirdPartyOpinions)
            addAll(profile.voiceSamples)
        }
        val checks = Checks(references, profile.sheet, allowedText, allowAgreement = proposalAccepted)

        try {
            val first = generate(request, profile, onStreamText)
            val problem = checks.of(first)

            if (problem == Problem.Agreement && first != null && profile.isDeceitful && !proposalAccepted) {
                lastDebug = Debug(first, firstFlagged = true, retried = false)
                synchronized(lock) { transcript += Message(false, first) }
                return Reply.Said(first, trackedVerbalBluff = true)
            }

            var text: String? = first
            var retried = false
            if (problem != Problem.None) {
                retried = true
                onStreamText?.invoke("\u2026")
                val retryRequest = when (problem) {
                    Problem.Agreement -> request.copy(system = request.system + "\n" + FIRM_REMINDER, temperature = 0.5f)
                    Problem.ContradictsAcceptance -> request.copy(system = request.system + "\n" + ACCEPTANCE_REMINDER, temperature = 0.4f)
                    Problem.Echo -> request.copy(system = request.system + "\n" + ECHO_REMINDER, temperature = 0.9f)
                    Problem.Cliche -> request.copy(system = request.system + "\n" + clicheReminder(profile), temperature = 0.7f)
                    Problem.Empty -> request.copy(system = request.system + "\n" + EMPTY_REMINDER, temperature = 0.6f)
                    is Problem.Claims -> request.copy(system = request.system + "\n" + claimReminder(problem.violations), temperature = 0.5f)
                    Problem.None -> request
                }
                val second = generate(retryRequest, profile, onStreamText)
                val candidate = second ?: if (problem is Problem.Echo || problem is Problem.Claims || problem == Problem.Cliche) first else null
                text = settle(candidate, problem, checks, snapshot.size)
            }
            lastDebug = Debug(
                first, problem == Problem.Agreement, retried, firstEchoed = problem == Problem.Echo,
                firstClaims = (problem as? Problem.Claims)?.violations?.map { it.reason }.orEmpty()
            )
            val said = text ?: return Reply.Failed("The leader said nothing usable")
            synchronized(lock) { transcript += Message(false, said) }
            return Reply.Said(said)
        } catch (e: LlmException) {
            return Reply.Failed(e.message ?: "The language model failed")
        } catch (e: RuntimeException) {
            return Reply.Failed("The language model failed: ${e.message}")
        }
    }

    private sealed interface Problem {
        data object None : Problem
        data object Empty : Problem
        data object Agreement : Problem
        data object ContradictsAcceptance : Problem
        data object Echo : Problem
        data object Cliche : Problem
        data class Claims(val violations: List<ClaimGuard.Violation>) : Problem {
            override fun hashCode(): Int = roboHash(violations)
        }
    }

    private class Checks(
        val references: List<String>,
        private val sheet: NationSheet?,
        private val allowedText: List<String>,
        val allowAgreement: Boolean = false
    ) {
        fun claims(text: String): List<ClaimGuard.Violation> = sheet?.let { ClaimGuard.violations(text, it, allowedText) }.orEmpty()
        fun echoes(text: String): Boolean = EchoGuard.echoedSentences(text, references).isNotEmpty()

        fun of(text: String?): Problem = when {
            text == null -> Problem.Empty
            !allowAgreement && CommitmentGuard.makesCommitment(text) -> Problem.Agreement
            allowAgreement && VerdictConsistencyGuard.contradictsAcceptance(text) -> Problem.ContradictsAcceptance
            echoes(text) -> Problem.Echo
            ChatbotClicheGuard.hasCliche(text) -> Problem.Cliche
            else -> claims(text).takeIf { it.isNotEmpty() }?.let { Problem.Claims(it) } ?: Problem.None
        }
    }

    private fun settle(candidate: String?, firstProblem: Problem, checks: Checks, salt: Int): String? {
        if (candidate == null) {
            return when {
                firstProblem == Problem.Agreement -> FALLBACKS[salt % FALLBACKS.size]
                firstProblem == Problem.ContradictsAcceptance || checks.allowAgreement ->
                    ACCEPTED_FALLBACKS[salt % ACCEPTED_FALLBACKS.size]
                else -> null
            }
        }
        if (!checks.allowAgreement && CommitmentGuard.makesCommitment(candidate)) return FALLBACKS[salt % FALLBACKS.size]
        if (checks.allowAgreement && VerdictConsistencyGuard.contradictsAcceptance(candidate)) return ACCEPTED_FALLBACKS[salt % ACCEPTED_FALLBACKS.size]
        var text = candidate
        if (checks.echoes(text)) {
            text = EchoGuard.withoutEchoes(text, checks.references)
            if (checks.echoes(text)) return PLAIN_REPLIES[salt % PLAIN_REPLIES.size]
        }
        val untrue = checks.claims(text)
        if (untrue.isNotEmpty()) {
            text = ClaimGuard.withoutViolations(text, untrue)
            if (text.isBlank()) return PLAIN_REPLIES[salt % PLAIN_REPLIES.size]
        }
        return text
    }

    private fun generate(
        request: LlmRequest,
        profile: LeaderProfile,
        onStreamText: ((String) -> Unit)?
    ): String? {
        val raw = if (onStreamText != null) {
            val acc = StringBuilder()
            val sink = LlmTokenSink { chunk ->
                acc.append(chunk)
                val preview = acc.toString().trimStart()
                if (preview.isNotEmpty() && !ReplyCleaner.looksLikeLeakedReasoning(preview)) {
                    onStreamText(preview)
                }
            }
            LlmStreamContext.withSink(sink) { backend.generate(request).text }
        } else {
            backend.generate(request).text
        }
        return ReplyCleaner.clean(raw, profile.leaderName)
    }

    fun send(playerText: String, profile: LeaderProfile, facts: NegotiationFacts): Reply {
        say(playerText)
        return reply(profile, facts)
    }

    companion object {
        const val REPLY_TOKEN_BUDGET = 1024
        const val CHAT_TOKEN_BUDGET = 115
        const val DEAL_TOKEN_BUDGET = 155

        fun inCharacterFallback(profile: LeaderProfile, salt: Int, proposalAccepted: Boolean = false): String {
            if (proposalAccepted) return ACCEPTED_FALLBACKS[salt % ACCEPTED_FALLBACKS.size]
            if (profile.atWar) return WAR_FALLBACKS[salt % WAR_FALLBACKS.size]
            return when (profile.relationship) {
                "Ally", "Friend", "Favorable" -> FRIENDLY_FALLBACKS[salt % FRIENDLY_FALLBACKS.size]
                "Enemy", "Unforgivable", "Competitor" -> HOSTILE_FALLBACKS[salt % HOSTILE_FALLBACKS.size]
                else -> NEUTRAL_FALLBACKS[salt % NEUTRAL_FALLBACKS.size]
            }
        }

        private const val FIRM_REMINDER = "Your previous reply wrongly agreed to, accepted or promised something, or thanked them for something. " +
            "Reply again: accept nothing, agree to nothing, promise nothing. Answer their words in keeping with your character."

        private const val ACCEPTANCE_REMINDER = "Your previous reply wrongly refused the offer, even though the game engine ACCEPTED it (or put forward a counteroffer card). " +
            "Reply again: state in character that these terms are acceptable and invite the player to confirm the trade card."

        private fun clicheReminder(profile: LeaderProfile) =
            "Your previous reply sounded like a modern chatbot or textbook. Reply again as ${profile.leaderName} of ${profile.nationName} in crisp, concrete historical speech grounded in your standing and shared history."

        private val ACCEPTED_FALLBACKS = listOf(
            "Very well. Those terms are acceptable to me — confirm the agreement when you are ready.",
            "We have an accord on these terms. Confirm the deal card so we may proceed.",
            "I find this arrangement acceptable. Confirm the terms before us."
        )

        private fun claimReminder(violations: List<ClaimGuard.Violation>) =
            "Your previous reply said things about your nation that contradict or go beyond your facts: " +
                violations.joinToString("; ") { "\"${it.sentence}\" (${it.reason})" } +
                ". Reply again. About your nation's state (wealth, wars, allies, cities, figures) say only what your facts state; if unsure, do not mention it."

        private const val ECHO_REMINDER = "Your previous reply repeated your example lines or your own earlier words. " +
            "Reply again in new words, answering exactly what the player just said."

        private const val EMPTY_REMINDER = "Your previous output was empty or contained internal analysis instead of spoken dialogue. " +
            "Output ONLY your direct spoken reply in first person (1 to 2 natural sentences) with no thinking steps or preamble."

        private val PLAIN_REPLIES = listOf("Speak plainly.", "Go on.", "I am listening.")

        private val WAR_FALLBACKS = listOf(
            "Our armies will settle this matter on the field, not with empty words.",
            "Unless you come bearing real terms of peace, waste no more of my time."
        )
        private val FRIENDLY_FALLBACKS = listOf(
            "You have my ear, friend — tell me plainly what you have in mind for our two realms.",
            "I hear you well enough. Speak clearly if you have a proposal to lay before my court."
        )
        private val HOSTILE_FALLBACKS = listOf(
            "Save your breath. State your business plainly or take your leave of my court.",
            "I have little patience for idle chatter. Come to the point."
        )
        private val NEUTRAL_FALLBACKS = listOf(
            "I hear your words. State plainly what you seek from my court.",
            "Speak clearly and to the point — what matter brings you before me?"
        )
        private val FALLBACKS = listOf(
            "Words are cheap. If you have terms, bring them to the trade table.",
            "I make no promises in conversation. Put your proposal to me at the trade table and I will judge it.",
            "Talk is pleasant, but agreements are made at the trade table, not here."
        )
    }
}
