package com.unciv.logic.commitments

import com.unciv.logic.commitments.llm.ChatPromptBuilder
import com.unciv.logic.commitments.llm.ChatSession
import com.unciv.logic.commitments.llm.ChatSnapshotCodec
import com.unciv.logic.commitments.llm.ChatbotClicheGuard
import com.unciv.logic.commitments.llm.CommitmentGuard
import com.unciv.logic.commitments.llm.JniLlamaCppBridge
import com.unciv.logic.commitments.llm.LeaderProfile
import com.unciv.logic.commitments.llm.LlmMessage
import com.unciv.logic.commitments.llm.LlmRequest
import com.unciv.logic.commitments.llm.MobileModelSpec
import com.unciv.logic.commitments.llm.PersuasionContext
import com.unciv.logic.commitments.llm.PersuasionEngine
import com.unciv.logic.commitments.llm.ReplyCleaner
import com.unciv.logic.commitments.llm.SavedLeaderChat
import com.unciv.logic.negotiation.NegotiationSystem
import org.junit.Assert
import org.junit.Test

class Stage14Tests {

    @Test
    fun `Gemma 4 prompt uses official turn and skipped thought channel tokens without start_of_turn or double bos`() {
        val req = LlmRequest(
            system = "You are Suleiman I, ruler of The Ottomans.",
            user = "hi",
            history = listOf(
                LlmMessage("user", "Greetings Sultan."),
                LlmMessage("assistant", "Speak quickly, envoy.")
            )
        )
        val prompt = JniLlamaCppBridge.buildPromptForModel(req, "/storage/llm-models/gemma-4-e2b-it-Q4_K_M.gguf")
        Assert.assertFalse("Gemma 4 must NOT use legacy <start_of_turn>", prompt.contains("<start_of_turn>"))
        Assert.assertFalse("Gemma 4 prompt must NOT prepend literal <bos>", prompt.startsWith("<bos>"))
        Assert.assertTrue(prompt.startsWith("<|turn>system\nYou are Suleiman I"))
        Assert.assertTrue(prompt.contains("<|turn>user\nGreetings Sultan.<turn|>\n"))
        Assert.assertTrue(prompt.contains("<|turn>model\nSpeak quickly, envoy.<turn|>\n"))
        Assert.assertTrue(prompt.endsWith("<|turn>user\nhi<turn|>\n<|turn>model\n<|channel>thought\nThinking skipped.\n<channel|>"))
    }

    @Test
    fun `native chat template auto-detects Llama 3, Gemma 3, Mistral, Qwen 3, and LFM25 ChatML`() {
        val req = LlmRequest(system = "You are Elizabeth.", user = "Hello")
        val llama = JniLlamaCppBridge.buildPromptForModel(req, "/models/custom.gguf", "<|start_header_id|>user<|end_header_id|>")
        Assert.assertTrue(llama.startsWith("<|start_header_id|>system<|end_header_id|>"))
        Assert.assertFalse(llama.startsWith("<|begin_of_text|>"))

        val gemma3 = JniLlamaCppBridge.buildPromptForModel(req, "/models/gemma-3-4b-it-Q4_K_M.gguf")
        Assert.assertTrue(gemma3.startsWith("<start_of_turn>user\n"))
        Assert.assertTrue(gemma3.endsWith("<end_of_turn>\n<start_of_turn>model\n"))

        val mistral = JniLlamaCppBridge.buildPromptForModel(req, "/models/custom.gguf", "[INST] {{ msg }} [/INST]")
        Assert.assertTrue(mistral.startsWith("[INST] "))
        Assert.assertTrue(mistral.endsWith(" [/INST]"))

        val qwen35 = JniLlamaCppBridge.buildPromptForModel(req, "/models/Qwen3.5-2B-Q4_K_M.gguf")
        Assert.assertTrue(qwen35.endsWith("<|im_start|>assistant\n<think>\n\n</think>\n"))
        Assert.assertFalse(JniLlamaCppBridge.supportsPrefixReuse("/models/Qwen3.5-2B-Q4_K_M.gguf"))
        Assert.assertFalse(JniLlamaCppBridge.supportsPrefixReuse("/models/LFM2.5-1.2B-Instruct-Q4_K_M.gguf"))
        Assert.assertTrue(JniLlamaCppBridge.supportsPrefixReuse("/models/Llama-3.2-3B-Instruct-Q4_K_M.gguf"))
    }

    @Test
    fun `LFM25 1_2B is both recommended default and fastest fallback while Gemma 4 is legacy`() {
        Assert.assertEquals("lfm2.5:1.2b", MobileModelSpec.RECOMMENDED_DEFAULT_TAG)
        Assert.assertEquals("lfm2.5-1.2b-q4", MobileModelSpec.FASTEST_FALLBACK_ID)
        Assert.assertEquals(4, MobileModelSpec.primaryCatalog().size)
        Assert.assertTrue(MobileModelSpec.legacyCatalog().any { it.id == "gemma4-e2b-q4" && it.isLegacy })
    }

    @Test
    fun `ReplyCleaner rejects leaked reasoning, punctuation-only, third-person narration, and strips ALL-CAPS tags`() {
        val leaked = "Thinking Process: 1. Analyze the User Input: The player simply said hi. This is a greeting."
        Assert.assertNull("Leaked thinking process must return null so ChatSession retries", ReplyCleaner.clean(leaked, "Suleiman I"))
        Assert.assertNull(ReplyCleaner.clean("...", "Elizabeth"))
        Assert.assertNull(ReplyCleaner.clean("Elizabeth looks at you coldly and narrows her eyes.", "Elizabeth"))

        val withChannel = "<|channel>thought\nLet me greet him proudly.<channel|>HOSTILE INSULT: Hail, envoy of Byzantium! State your business."
        Assert.assertEquals("Hail, envoy of Byzantium! State your business.", ReplyCleaner.clean(withChannel, "Suleiman I"))
        Assert.assertEquals("The player spoke rudely.", ChatPromptBuilder.sanitizeToneNote("HOSTILE INSULT: The player spoke rudely."))
    }

    @Test
    fun `CommitmentGuard catches negative-action promises and verbal defence promises`() {
        Assert.assertTrue(CommitmentGuard.makesCommitment("I promise I will never attack your cities."))
        Assert.assertTrue(CommitmentGuard.makesCommitment("I will defend Egypt against the Huns."))
        Assert.assertFalse(CommitmentGuard.makesCommitment("I refuse to make any promise here."))
        Assert.assertTrue(ChatbotClicheGuard.hasCliche("I appreciate your honesty and value the delicate balance of power."))
    }

    @Test
    fun `PersuasionEngine rewards grounded leverage and does not penalise benign army buildup remarks`() {
        val weakerCtx = PersuasionContext(
            aiLeaderName = "Attila",
            sharedEnemies = listOf("Rome"),
            playerForce = 50f,
            aiForce = 120f
        )
        val benign = PersuasionEngine.evaluate("I will build up my army before winter.", weakerCtx)
        Assert.assertFalse("Benign army buildup must never backfire", benign.backfired)
        Assert.assertEquals(0f, benign.opinionDelta, 0.001f)

        val emptyThreat = PersuasionEngine.evaluate("Kneel or I will crush you and burn your cities!", weakerCtx)
        Assert.assertTrue(emptyThreat.backfired)
        Assert.assertEquals(-3f, emptyThreat.opinionDelta, 0.001f)

        val sharedEnemy = PersuasionEngine.evaluate("We must unite against Rome, our common enemy!", weakerCtx)
        Assert.assertTrue(sharedEnemy.bonus > 0f)
        Assert.assertNotNull(sharedEnemy.uiNotice)
    }

    @Test
    fun `hasTradeOrBargainingCue ignores idioms like more than welcome when no prior trade draft exists`() {
        Assert.assertFalse(NegotiationSystem.hasTradeOrBargainingCue("You are more than welcome, friend.", hasPreviousDraft = false))
        Assert.assertTrue(NegotiationSystem.hasTradeOrBargainingCue("Can you give me a bit more?", hasPreviousDraft = true))
        Assert.assertTrue(NegotiationSystem.isConditionalFuturePromise("If you give me 100 gold, I promise not to attack you."))
        Assert.assertTrue(
            NegotiationSystem.isThirdPartyStatusReport(
                "Good news, the Huns have agreed not to attack us.",
                listOf("The Huns")
            )
        )
    }

    @Test
    fun `warlike AI leaders do not spam Non-Aggression Pacts in peacetime unless afraid or fighting another war`() {
        val aggressivePeace = ProactiveDiplomacy.considerProposal(
            aiCiv = "Denmark",
            aiLeaderName = "Harald Bluetooth",
            humanCiv = "Byzantium",
            currentTurn = 51,
            lastProposalTurn = null,
            relationship = Relationship.Favorable,
            atWarWithHuman = false,
            commonEnemiesOfAi = emptyList(),
            aiGold = 200,
            aiGoldPerTurn = 10,
            existingOpenCommitments = emptyList(),
            willingnessToDeclareWar = 8f,
            isAtWarWithAnyone = false
        )
        Assert.assertNull("Aggressive leader at peace should not beg for a Non-Aggression Pact", aggressivePeace)

        val afraidPact = ProactiveDiplomacy.considerProposal(
            aiCiv = "Denmark",
            aiLeaderName = "Harald Bluetooth",
            humanCiv = "Byzantium",
            currentTurn = 51,
            lastProposalTurn = null,
            relationship = Relationship.Afraid,
            atWarWithHuman = false,
            commonEnemiesOfAi = emptyList(),
            aiGold = 200,
            aiGoldPerTurn = 10,
            existingOpenCommitments = emptyList(),
            willingnessToDeclareWar = 8f,
            isAtWarWithAnyone = false
        )
        Assert.assertNotNull(afraidPact)
    }

    @Test
    fun `ChatSnapshotCodec persists lastProactiveTurn and diplomatic chronicle across save and load`() {
        val saved = listOf(
            SavedLeaderChat(
                key = "Denmark>Byzantium",
                messages = listOf(ChatSession.Message(false, "Let us sign a pact.")),
                lastProactiveTurn = 51,
                chronicle = listOf("Turn 40: Byzantium and Denmark signed a peace treaty.")
            )
        )
        val encoded = ChatSnapshotCodec.encode(saved)
        val decoded = ChatSnapshotCodec.decode(encoded)
        Assert.assertEquals(1, decoded.size)
        Assert.assertEquals(51, decoded.single().lastProactiveTurn)
        Assert.assertEquals(listOf("Turn 40: Byzantium and Denmark signed a peace treaty."), decoded.single().chronicle)
    }

    @Test
    fun `systemPrompt keeps historical character without strategy game phrasing`() {
        val f = Fixture()
        val profile = LeaderProfile(
            leaderName = "Harald Bluetooth",
            nationName = "Denmark",
            traits = listOf("bold", "warlike"),
            relationship = "Neutral",
            atWar = false,
            giftCredit = 0,
            strength = "greater than yours"
        )
        val prompt = ChatPromptBuilder.systemPrompt(profile, NegotiationFacts.build(f.manager, "Denmark", "Byzantium"))
        Assert.assertTrue(prompt.contains("Never sound like a modern chatbot"))
        Assert.assertFalse("Opening must drop 'in a strategy game'", prompt.contains("in a strategy game"))
        Assert.assertTrue(prompt.contains("holding court"))
    }
}
