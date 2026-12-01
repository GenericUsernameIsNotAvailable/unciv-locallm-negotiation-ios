package com.unciv.logic.commitments.llm

import com.unciv.logic.commitments.roboHash
import kotlin.math.roundToInt

data class PersuasionContext(
    val aiLeaderName: String,
    val sharedEnemies: List<String> = emptyList(),
    val playerForce: Float = 0f,
    val aiForce: Float = 0f,
    val playerHasRecentConquests: Boolean = false,
    val hasBindingOfferBacking: Boolean = false,
    val boldWeight: Float = 5f,
    val loyalWeight: Float = 5f,
    val commerceWeight: Float = 5f,
    val diplomacyWeight: Float = 5f,
    val afraidOfPlayer: Boolean = false
) {
    override fun hashCode(): Int = roboHash(
        aiLeaderName, sharedEnemies, playerForce, aiForce, playerHasRecentConquests,
        hasBindingOfferBacking, boldWeight, loyalWeight, commerceWeight, diplomacyWeight, afraidOfPlayer
    )
}

data class PersuasionResult(
    val bonus: Float = 0f,
    val opinionDelta: Float = 0f,
    val backfired: Boolean = false,
    val uiNotice: String? = null,
    val promptNote: String? = null
) {
    override fun hashCode(): Int = roboHash(bonus, opinionDelta, backfired, uiNotice, promptNote)
}

object PersuasionEngine {
    const val MAX_TURN_PERSUASION_BONUS = 0.25f
    private const val BACKFIRE_OPINION_PENALTY = -3f

    private val sharedEnemyCue = Regex(
        """\b(?:common\s+enem(?:y|ies)|shared\s+enem(?:y|ies)|both\s+(?:at\s+war|fighting)|together\s+against|unite\s+against|mutual\s+foe|stop\s+(?:their|the)\s+aggression)\b""",
        RegexOption.IGNORE_CASE
    )
    private val militaryStrengthCue = Regex(
        """\b(?:my\s+(?:army|armies|forces|legions|military|troops)\s+(?:is|are)\s+(?:stronger|superior|vast|mighty|overwhelming)|outnumber|superior\s+force|we\s+have\s+conquered|our\s+conquests|mighty\s+army)\b""",
        RegexOption.IGNORE_CASE
    )
    private val coerciveThreatCue = Regex(
        """\b(?:crushed|crush\s+you|destroy\s+you|march\s+on\s+your|burn\s+your\s+cities|kneel\s+or|submit\s+or|obey\s+or|or\s+else\s+(?:my|our)\s+(?:army|troops|forces)|surrender\s+now\s+or|face\s+(?:my|our)\s+wrath|wipe\s+you\s+out)\b""",
        RegexOption.IGNORE_CASE
    )
    private val benignBuildupCue = Regex(
        """\b(?:build\s+up\s+(?:my|our)\s+(?:army|forces|defences|defenses|military)|train\s+more\s+(?:troops|units)|strengthen\s+(?:my|our)\s+(?:army|defences|defenses|borders))\b""",
        RegexOption.IGNORE_CASE
    )
    private val mutualInterestCue = Regex(
        """\b(?:mutual(?:ly)?\s+benefi(?:t|cial)|both\s+(?:of\s+us\s+)?(?:gain|profit|benefit)|prosper\s+together|common\s+interest|fair\s+exchange|for\s+the\s+good\s+of\s+both)\b""",
        RegexOption.IGNORE_CASE
    )

    fun evaluate(playerText: String, ctx: PersuasionContext): PersuasionResult {
        val text = playerText.trim()
        if (text.isEmpty()) return PersuasionResult()

        val playerRatio = if (ctx.aiForce <= 0f) {
            if (ctx.playerForce > 0f) 2.0f else 1.0f
        } else {
            ctx.playerForce / ctx.aiForce
        }

        if (coerciveThreatCue.containsMatchIn(text) && !benignBuildupCue.containsMatchIn(text)) {
            if (playerRatio < 0.95f && !ctx.afraidOfPlayer) {
                return PersuasionResult(
                    bonus = 0f,
                    opinionDelta = BACKFIRE_OPINION_PENALTY,
                    backfired = true,
                    uiNotice = "[Persuasion Failed (-3 opinion): ${ctx.aiLeaderName} saw through your empty military threat — their forces outmatch yours.]",
                    promptNote = "The player tried to intimidate you with a military threat, but your army is stronger than theirs; dismiss their empty bluff."
                )
            }
        }

        val reasons = ArrayList<String>()
        var totalBonus = 0f

        val mentionsSharedEnemy = sharedEnemyCue.containsMatchIn(text) ||
            ctx.sharedEnemies.any { enemy -> text.contains(enemy, ignoreCase = true) }
        if (ctx.sharedEnemies.isNotEmpty() && mentionsSharedEnemy) {
            val weight = (0.75f + (ctx.loyalWeight + ctx.diplomacyWeight) / 40f).coerceIn(0.75f, 1.25f)
            totalBonus += 0.12f * weight
            reasons += "shared enemy (${ctx.sharedEnemies.first()})"
        }

        if ((militaryStrengthCue.containsMatchIn(text) || coerciveThreatCue.containsMatchIn(text)) &&
            !benignBuildupCue.containsMatchIn(text) &&
            (playerRatio >= 1.25f || ctx.afraidOfPlayer || (playerRatio >= 1.05f && ctx.playerHasRecentConquests))
        ) {
            val weight = if (ctx.afraidOfPlayer) 1.3f else (1.15f - ctx.boldWeight / 20f).coerceIn(0.65f, 1.15f)
            totalBonus += 0.10f * weight
            reasons += "verified military strength"
        }

        if (mutualInterestCue.containsMatchIn(text) || ctx.hasBindingOfferBacking) {
            val weight = (0.75f + (ctx.commerceWeight + ctx.diplomacyWeight) / 40f).coerceIn(0.75f, 1.25f)
            val base = if (ctx.hasBindingOfferBacking) 0.08f else 0.05f
            totalBonus += base * weight
            reasons += if (ctx.hasBindingOfferBacking) "backed by concrete terms" else "mutual interest"
        }

        val clamped = totalBonus.coerceIn(0f, MAX_TURN_PERSUASION_BONUS)
        if (clamped <= 0.005f) return PersuasionResult()

        val pct = (clamped * 100f).roundToInt().coerceAtLeast(1)
        val reasonStr = reasons.joinToString(", ")
        return PersuasionResult(
            bonus = clamped,
            opinionDelta = 0f,
            backfired = false,
            uiNotice = "[Persuasion (+$pct%): ${ctx.aiLeaderName} weighed your argument ($reasonStr).]",
            promptNote = "The player made a grounded point ($reasonStr) that carries real weight with you."
        )
    }
}
