package com.unciv.logic.negotiation

import com.unciv.logic.civilization.Civilization
import com.unciv.logic.civilization.diplomacy.DiplomacyManager
import com.unciv.logic.civilization.diplomacy.DiplomaticModifiers
import com.unciv.logic.commitments.DealDraft
import com.unciv.logic.commitments.roboHash
import com.unciv.logic.commitments.llm.BackgroundLlmRunner
import com.unciv.logic.commitments.llm.ChatSession
import com.unciv.logic.commitments.llm.ChatSnapshotCodec
import com.unciv.logic.commitments.llm.ClassicTradeDraft
import com.unciv.logic.commitments.llm.JniLlamaCppBridge
import com.unciv.logic.commitments.llm.LeaderProfile
import com.unciv.logic.commitments.llm.LlmBackend
import com.unciv.logic.commitments.llm.LlmEndpoint
import com.unciv.logic.commitments.llm.LlmRequest
import com.unciv.logic.commitments.llm.LlmResponse
import com.unciv.logic.commitments.llm.ManipulationTracker
import com.unciv.logic.commitments.llm.MobileModelSpec
import com.unciv.logic.commitments.llm.NativeLlmBridge
import com.unciv.logic.commitments.llm.OnDeviceLlmBackend
import com.unciv.logic.commitments.llm.OnDeviceModelManager
import com.unciv.logic.commitments.llm.OpenAiCompatibleBackend
import com.unciv.logic.commitments.llm.PersuasionEngine
import com.unciv.logic.commitments.llm.PersonalityDescriber
import com.unciv.logic.commitments.llm.SavedLeaderChat
import com.unciv.models.ruleset.nation.Nation
import com.unciv.models.ruleset.nation.PersonalityValue
import com.unciv.models.translations.tr
import com.unciv.ui.screens.victoryscreen.RankingType
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Properties
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

internal object LeaderProfiles {
    private const val STRONG_TRAIT = 7f
    private const val MAX_REASONS = 4
    private const val MAX_ENEMIES = 3
    private const val MAX_THIRD_PARTY = 4

    fun of(ai: Civilization, human: Civilization, playerText: String = ""): LeaderProfile {
        val personality = ai.getPersonality()
        val personalityMap = PersonalityValue.entries.associate { it.name to personality[it] }
        val traits = PersonalityValue.entries
            .filter { personality[it] >= STRONG_TRAIT }
            .map { it.description.lowercase() }
            .toMutableList()
        if (personality[PersonalityValue.Loyal] <= 3f) traits += "fickle"
        if (personality[PersonalityValue.DeclareWar] <= 2f) traits += "peaceful"

        val diplomacy = ai.getDiplomacyManager(human)
        val relationship = diplomacy?.relationshipLevel()?.name ?: "Neutral"
        val atWar = ai.isAtWarWith(human)
        val pairKey = "${ai.civID}>${human.civID}"
        val history = buildHistory(ai, human, pairKey)
        val hasRecentWarOrTension = atWar ||
            (diplomacy?.turnsToPeaceTreaty() ?: 0) > 0 ||
            relationship == "Enemy" ||
            relationship == "Unforgivable" ||
            history.any { it.contains("war", ignoreCase = true) || it.contains("betray", ignoreCase = true) }

        val leaderName = ai.nation.leaderName.ifBlank { ai.civName }
        return LeaderProfile(
            leaderName = leaderName,
            nationName = ai.civName,
            traits = traits,
            relationship = relationship,
            atWar = atWar,
            giftCredit = diplomacy?.getGoldGifts()?.coerceAtLeast(0) ?: 0,
            strength = LeaderProfile.describeStrength(
                ai.getStatForRanking(RankingType.Force).toFloat(),
                human.getStatForRanking(RankingType.Force).toFloat()
            ),
            voiceSamples = voiceSamples(ai.nation, hostile = atWar || relationship == "Enemy" || relationship == "Unforgivable"),
            background = LeaderProfile.backgroundFromIntro(ai.nation.startIntroPart1.tr(hideIcons = true)),
            temperament = PersonalityDescriber.describe(personalityMap),
            reasons = reasons(diplomacy),
            situation = LeaderProfile.describeSituation(atWar, enemiesKnownTo(ai, human)),
            sheet = NationSheets.of(ai, human),
            playerLeaderName = human.nation.leaderName.ifBlank { human.civName }.tr(hideIcons = true),
            playerNationName = human.civName.tr(hideIcons = true),
            voiceStyle = describeVoiceStyle(personalityMap, relationship, atWar, hasRecentWarOrTension),
            history = history,
            thirdPartyOpinions = buildThirdPartyOpinions(ai, human, playerText),
            isDeceitful = personality[PersonalityValue.Loyal] <= 3f && !atWar,
            ponderingLines = buildPonderingLines(leaderName, ai.civName, relationship, atWar)
        )
    }

    fun describeVoiceStyle(
        personality: Map<String, Float>,
        relationship: String,
        atWar: Boolean,
        hasRecentWarOrTension: Boolean
    ): String {
        val declareWar = personality["DeclareWar"] ?: 5f
        val aggressive = personality["Aggressive"] ?: declareWar
        val commerce = personality["Commerce"] ?: personality["Gold"] ?: 5f
        val diplomacy = personality["Diplomacy"] ?: 5f
        val faith = personality["Faith"] ?: 5f
        val science = personality["Science"] ?: 5f
        val culture = personality["Culture"] ?: 5f
        val loyal = personality["Loyal"] ?: 5f

        val base = when {
            declareWar >= 7f || aggressive >= 7f ->
                "Fierce, blunt, and commanding; speak like a seasoned warlord who respects strength over flattery."
            commerce >= 7f || diplomacy >= 7f ->
                "Courtly, shrewd, and composed; weigh every word like a sovereign guarding crown and purse."
            faith >= 7f ->
                "Solemn, devout, and resonant; frame statecraft through conviction and providence."
            science >= 7f ->
                "Dry, incisive, and calculating; favour sharp observation over empty pomp."
            culture >= 7f ->
                "Regal, eloquent, and proud of your people's renown; carry yourself with aristocratic poise."
            loyal <= 3f ->
                "Smooth, guarded, and opportunistic; keep your true hand hidden behind polite composure."
            else ->
                "Dignified, direct, and grounded in practical statecraft."
        }
        val modifier = when {
            atWar -> " Keep your edge razor-sharp — you are speaking to a wartime foe."
            hasRecentWarOrTension -> " Let icy restraint and hard memory of past conflict colour your tone."
            relationship == "Ally" || relationship == "Friend" -> " Allow genuine warmth and candour between trusted rulers."
            relationship == "Afraid" -> " Speak with taut caution, mindful of their power."
            else -> ""
        }
        return base + modifier
    }

    fun buildHistory(ai: Civilization, human: Civilization, pairKey: String): List<String> = buildList {
        addAll(ChatStore.chronicleFor(pairKey))
        val diplo = ai.getDiplomacyManager(human)
        val peaceTurns = diplo?.turnsToPeaceTreaty() ?: 0
        if (peaceTurns > 0 && none { it.contains("peace treaty", ignoreCase = true) }) {
            add("You and ${human.civName} signed a peace treaty that still has $peaceTurns turns remaining.")
        }
        val capturedFromAi = human.cities.filter { it.foundingCivObject == ai }.map { it.name.tr(hideIcons = true) }
        if (capturedFromAi.isNotEmpty()) {
            add("${human.civName} currently holds your former city of ${capturedFromAi.first()}.")
        }
        val capturedFromHuman = ai.cities.filter { it.foundingCivObject == human }.map { it.name.tr(hideIcons = true) }
        if (capturedFromHuman.isNotEmpty()) {
            add("You currently hold ${capturedFromHuman.first()}, once founded by ${human.civName}.")
        }
        val defeatedKnown = ai.gameInfo.civilizations
            .filter { it.isMajorCiv() && it.isDefeated() && (ai.knows(it) || human.knows(it)) }
            .take(2)
            .map { it.civName }
        if (defeatedKnown.isNotEmpty()) {
            add("Fallen empires in this world: ${defeatedKnown.joinToString(", ")}.")
        }
    }.distinct().takeLast(ChatSnapshotCodec.MAX_CHRONICLE_ENTRIES_PER_PAIR)

    fun buildThirdPartyOpinions(ai: Civilization, human: Civilization, playerText: String): List<String> {
        val otherMajors = ai.gameInfo.civilizations.filter { it.isMajorCiv() && it != ai && it != human }
        if (otherMajors.isEmpty()) return emptyList()

        val lowerInput = playerText.lowercase()
        val mentioned = if (lowerInput.isBlank()) emptyList() else otherMajors.filter { civ ->
            lowerInput.contains(civ.civName.lowercase()) ||
                (civ.nation.leaderName.length >= 4 && lowerInput.contains(civ.nation.leaderName.lowercase()))
        }

        val lines = ArrayList<String>()
        val includedIds = HashSet<String>()

        for (civ in mentioned) {
            includedIds += civ.civID
            lines += describeThirdPartyStanding(ai, civ)
        }

        val mutual = otherMajors.filter { it.civID !in includedIds && !it.isDefeated() && ai.knows(it) && human.knows(it) }
        for (civ in mutual) {
            if (lines.size >= MAX_THIRD_PARTY) break
            includedIds += civ.civID
            lines += describeThirdPartyStanding(ai, civ)
        }
        return lines
    }

    private fun describeThirdPartyStanding(ai: Civilization, other: Civilization): String {
        if (!ai.knows(other)) {
            return "You have never met ${other.civName} (${other.nation.leaderName}) and know nothing of them."
        }
        if (other.isDefeated()) {
            return "${other.civName} (${other.nation.leaderName}) has already been wiped out."
        }
        val diplo = ai.getDiplomacyManager(other)
        val standing = when {
            ai.isAtWarWith(other) -> "at war with them"
            diplo == null -> "neutral towards them"
            else -> "standing: ${diplo.relationshipLevel().name}"
        }
        return "${other.civName} (${other.nation.leaderName}): $standing."
    }

    fun buildPonderingLines(
        leaderName: String,
        nationName: String,
        relationship: String,
        atWar: Boolean
    ): List<String> = when {
        atWar -> listOf(
            "$leaderName studies the war map before answering…",
            "$leaderName narrows their eyes over the dispatch…"
        )
        relationship == "Ally" || relationship == "Friend" || relationship == "Favorable" -> listOf(
            "$leaderName considers your words with a thoughtful nod…",
            "$leaderName weighs your counsel for $nationName…"
        )
        relationship == "Enemy" || relationship == "Unforgivable" || relationship == "Competitor" -> listOf(
            "$leaderName eyes you coldly before replying…",
            "$leaderName measures your words with quiet suspicion…"
        )
        else -> listOf(
            "$leaderName pauses to weigh your words…",
            "$leaderName considers the matter before answering…"
        )
    }

    private fun reasons(diplomacy: DiplomacyManager?): List<String> =
        diplomacy?.diplomaticModifiers?.entries.orEmpty()
            .sortedByDescending { abs(it.value) }
            .filter { abs(it.value) >= 1f }
            .mapNotNull { DiplomaticModifiers.safeValueOf(it.key)?.text }
            .filter { '[' !in it }
            .map { LeaderProfile.perspectiveReason(it.tr(hideIcons = true)) }
            .take(MAX_REASONS)

    fun enemiesKnownTo(ai: Civilization, human: Civilization): List<String> =
        ai.getCivsAtWarWith().filter { it != human && human.knows(it) }.map { it.civName }.take(MAX_ENEMIES)

    private fun voiceSamples(nation: Nation, hostile: Boolean): List<String> {
        val lines = if (hostile) listOf(nation.hateHello, nation.attacked) else listOf(nation.neutralHello)
        return LeaderProfile.pickVoiceSamples(lines.filter { it.isNotBlank() }.map { it.tr(hideIcons = true) })
            .filter { it.split(' ').size >= 2 }
    }
}

object PlatformLlm {
    @Volatile var nativeBridge: NativeLlmBridge? = if (JniLlamaCppBridge.isNativeLibraryAvailable) JniLlamaCppBridge else null
    @Volatile var modelsDirectory: File? = null
    @Volatile var orientationHandler: ((activity: Any?, inChat: Boolean) -> Unit)? = null

    fun applyChatOrientation(inChat: Boolean, activity: Any? = null) {
        try {
            orientationHandler?.invoke(activity, inChat)
        } catch (_: Throwable) {
        }
    }

    fun resolveModelsDirectory(): File {
        modelsDirectory?.let { dir -> if (dir.exists() || dir.mkdirs()) return dir }
        try {
            val gdxFiles = com.badlogic.gdx.Gdx.files
            if (gdxFiles != null && gdxFiles.localStoragePath != null) {
                val dir = gdxFiles.local("llm-models").file()
                if (dir.exists() || dir.mkdirs()) return dir
            }
        } catch (_: Throwable) {}
        val localDir = File("llm-models")
        if (localDir.exists() || localDir.mkdirs()) return localDir
        return File(System.getProperty("java.io.tmpdir", "."), "unciv-llm-models").apply { mkdirs() }
    }
}

object LlmSettings {
    const val DEFAULT_URL = "http://localhost:11434/v1"
    const val DEFAULT_MODEL = MobileModelSpec.RECOMMENDED_DEFAULT_TAG
    private const val SETTINGS_FILE_NAME = "llm-settings.properties"
    private const val PROP_SELECTED_MODEL = "selectedModel"
    private const val UNLOAD_GRACE_MS = 10_000L

    @Volatile var modelOverride: String? = null
    @Volatile var urlOverride: String? = null
    @Volatile var reasoningEffort: String? = "none"
    @Volatile var semanticParsingEnabled: Boolean = true
    @Volatile var strategicAiEnabled: Boolean = true
    @Volatile var preferOnDevice: Boolean = true
    @Volatile var lastAutoDownloadError: String? = null

    @Volatile private var persistedLoaded: Boolean = false
    private val unloadGeneration = AtomicInteger(0)
    private val autoDownloadLock = Any()

    val modelManager = OnDeviceModelManager { PlatformLlm.resolveModelsDirectory() }

    val onDeviceBackend = OnDeviceLlmBackend(
        bridgeProvider = { PlatformLlm.nativeBridge },
        modelManager = modelManager,
        selectedSpec = { selectedDefaultSpec() }
    )

    private fun settingsFile(): File = File(PlatformLlm.resolveModelsDirectory(), SETTINGS_FILE_NAME)

    private fun ensurePersistedLoaded() {
        if (persistedLoaded) return
        persistedLoaded = true
        try {
            val f = settingsFile()
            if (f.isFile) {
                val props = Properties()
                FileInputStream(f).use { props.load(it) }
                val saved = props.getProperty(PROP_SELECTED_MODEL)?.trim()
                if (!saved.isNullOrBlank() && modelOverride == null) {
                    modelOverride = saved
                }
            }
        } catch (_: Throwable) {
        }
    }

    fun selectModel(modelIdOrTag: String) {
        persistedLoaded = true
        val previous = modelOverride
        modelOverride = modelIdOrTag
        try {
            val f = settingsFile()
            f.parentFile?.mkdirs()
            val props = Properties()
            if (f.isFile) {
                FileInputStream(f).use { props.load(it) }
            }
            props.setProperty(PROP_SELECTED_MODEL, modelIdOrTag)
            FileOutputStream(f).use { props.store(it, "Unciv-LLM On-Device Model Settings") }
        } catch (_: Throwable) {
        }
        if (previous != null && !previous.equals(modelIdOrTag, ignoreCase = true)) {
            onDiplomacyClosed(immediate = true)
        }
    }

    fun selectedDefaultSpec(): MobileModelSpec {
        ensurePersistedLoaded()
        val id = modelOverride ?: System.getenv("UNCIV_LLM_MODEL") ?: DEFAULT_MODEL
        return MobileModelSpec.byIdOrDefault(id, modelManager.customModels())
    }

    fun current(): LlmEndpoint {
        ensurePersistedLoaded()
        return LlmEndpoint(
            baseUrl = urlOverride ?: System.getenv("UNCIV_LLM_URL") ?: DEFAULT_URL,
            model = modelOverride ?: System.getenv("UNCIV_LLM_MODEL") ?: DEFAULT_MODEL,
            apiKey = System.getenv("UNCIV_LLM_KEY")
        )
    }

    fun isUsingOnDevice(): Boolean = preferOnDevice && PlatformLlm.nativeBridge != null

    fun ensureFastestFallbackDownloadedIfNone(
        onProgress: (downloadedMb: Int, totalMb: Int) -> Unit = { _, _ -> }
    ): Boolean = synchronized(autoDownloadLock) {
        if (!isUsingOnDevice()) return false
        if (modelManager.hasAnyDownloadedModel()) {
            lastAutoDownloadError = null
            return false
        }
        val fallback = MobileModelSpec.fastestFallback()
        return try {
            lastAutoDownloadError = null
            modelManager.download(fallback, onProgress)
            true
        } catch (e: Throwable) {
            lastAutoDownloadError = e.message ?: e.javaClass.simpleName
            false
        }
    }

    fun warmUpBackgroundModel(): String {
        unloadGeneration.incrementAndGet()
        if (isUsingOnDevice()) {
            try { onDeviceBackend.warmUp() } catch (_: Throwable) {}
            return statusDescription()
        }
        val cfg = current()
        BackgroundLlmRunner.ensureRunning(
            configuredBaseUrl = cfg.baseUrl,
            spec = selectedDefaultSpec(),
            modelManager = modelManager
        )
        return statusDescription()
    }

    fun prePrefillSystemPrompt(systemPrompt: String) {
        if (!isUsingOnDevice() || systemPrompt.isBlank()) return
        unloadGeneration.incrementAndGet()
        try {
            onDeviceBackend.prePrefill(systemPrompt)
        } catch (_: Throwable) {
        }
    }

    fun statusDescription(): String {
        val preferred = selectedDefaultSpec()
        val active = onDeviceBackend.resolveActiveSpec()
        val bridge = PlatformLlm.nativeBridge
        val err = lastAutoDownloadError
        return when {
            preferOnDevice && bridge != null && active != null -> {
                val rt = onDeviceBackend.runtimeSummary()
                val suffix = when {
                    rt.isNotBlank() -> rt
                    active.id != preferred.id -> "fallback — ★ Default: ${preferred.ollamaTag}"
                    else -> "ready"
                }
                "On-Device (${active.ollamaTag}, $suffix)"
            }
            preferOnDevice && bridge != null && err != null ->
                "On-Device (download failed: $err)"
            preferOnDevice && bridge != null ->
                "On-Device (${bridge.runtimeName}, ${preferred.ollamaTag}, download required)"
            BackgroundLlmRunner.managedStatusLabel != null ->
                BackgroundLlmRunner.managedStatusLabel!!
            active != null ->
                "Local GGUF (${active.ollamaTag} — auto-starts in background)"
            else ->
                "Local Model (${current().model} — auto-managed in background)"
        }
    }

    fun createBackend(): LlmBackend = object : LlmBackend {
        override val isAvailable: Boolean
            get() = if (isUsingOnDevice()) onDeviceBackend.isAvailable else true

        override fun generate(request: LlmRequest): LlmResponse {
            unloadGeneration.incrementAndGet()
            if (isUsingOnDevice()) return onDeviceBackend.generate(request)
            val cfg = current()
            val activeUrl = BackgroundLlmRunner.ensureRunning(
                configuredBaseUrl = cfg.baseUrl,
                spec = selectedDefaultSpec(),
                modelManager = modelManager
            )
            return OpenAiCompatibleBackend(activeUrl, cfg.model, cfg.apiKey).generate(request)
        }
    }

    @JvmOverloads
    fun onDiplomacyClosed(immediate: Boolean = false) {
        val gen = unloadGeneration.incrementAndGet()
        if (immediate) {
            onDeviceBackend.unload()
            val cfg = current()
            BackgroundLlmRunner.stopManagedModelAsync(cfg.baseUrl, cfg.model)
            return
        }
        Thread {
            try {
                Thread.sleep(UNLOAD_GRACE_MS)
                if (unloadGeneration.get() == gen) {
                    onDeviceBackend.unload()
                    val cfg = current()
                    BackgroundLlmRunner.stopManagedModelAsync(cfg.baseUrl, cfg.model)
                }
            } catch (_: Throwable) {
            }
        }.apply {
            name = "Unciv-LLM-Deferred-Unload"
            isDaemon = true
            start()
        }
    }
}

internal data class TurnScopedDeal(val draft: DealDraft, val createdTurn: Int) {
    override fun hashCode(): Int = roboHash(draft, createdTurn)
}

internal data class TrackedVerbalBluff(val turn: Int, val text: String) {
    override fun hashCode(): Int = roboHash(turn, text)
}

internal object ChatStore {
    private var gameId = ""
    private var loadedData = ""
    private val sessions = HashMap<String, ChatSession>()
    private val trackers = HashMap<String, ManipulationTracker>()
    private val chronicles = HashMap<String, MutableList<String>>()
    private val lastTradeDrafts = HashMap<String, ClassicTradeDraft>()
    private val pendingProactiveDeals = HashMap<String, TurnScopedDeal>()
    private val lastProactiveTurns = HashMap<String, Int>()
    private val turnPersuasionUsed = HashMap<String, Pair<Int, Float>>()
    private val verbalBluffs = HashMap<String, TrackedVerbalBluff>()
    private var lastGlobalProactiveTurn: Int = -1000

    @Synchronized
    private fun syncGame(gameId: String, chatData: String, createSession: () -> ChatSession) {
        if (gameId != this.gameId) {
            this.gameId = gameId
            this.loadedData = ""
            sessions.clear()
            trackers.clear()
            chronicles.clear()
            lastTradeDrafts.clear()
            pendingProactiveDeals.clear()
            lastProactiveTurns.clear()
            turnPersuasionUsed.clear()
            verbalBluffs.clear()
            lastGlobalProactiveTurn = -1000
        }
        if (chatData.isNotEmpty() && chatData != loadedData && sessions.isEmpty() && chronicles.isEmpty()) {
            loadedData = chatData
            for (saved in ChatSnapshotCodec.decode(chatData)) {
                val s = createSession()
                s.restoreMessages(saved.messages)
                sessions[saved.key] = s
                val t = ManipulationTracker()
                t.restoreFlags(saved.recentFlatteries, saved.recentFlatteryAsks, saved.hostileStrikes)
                trackers[saved.key] = t
                if (saved.chronicle.isNotEmpty()) {
                    chronicles[saved.key] = ArrayList(saved.chronicle.takeLast(ChatSnapshotCodec.MAX_CHRONICLE_ENTRIES_PER_PAIR))
                }
                saved.lastProactiveTurn?.let { turn ->
                    lastProactiveTurns[saved.key] = turn
                    if (turn > lastGlobalProactiveTurn) lastGlobalProactiveTurn = turn
                }
            }
        }
    }

    @Synchronized
    fun sessionFor(gameId: String, chatData: String, key: String, create: () -> ChatSession): ChatSession {
        syncGame(gameId, chatData, create)
        return sessions.getOrPut(key, create)
    }

    @Synchronized
    fun trackerFor(gameId: String, chatData: String, key: String, createSession: () -> ChatSession): ManipulationTracker {
        syncGame(gameId, chatData, createSession)
        return trackers.getOrPut(key) { ManipulationTracker() }
    }

    @Synchronized
    fun addChronicleEntry(key: String, entry: String) {
        val clean = entry.trim()
        if (clean.isEmpty()) return
        val list = chronicles.getOrPut(key) { ArrayList() }
        if (list.lastOrNull() == clean) return
        list += clean
        while (list.size > ChatSnapshotCodec.MAX_CHRONICLE_ENTRIES_PER_PAIR) {
            list.removeAt(0)
        }
    }

    @Synchronized
    fun chronicleFor(key: String): List<String> = chronicles[key]?.toList().orEmpty()

    @Synchronized
    fun addTurnPersuasionBonus(key: String, turn: Int, delta: Float): Float {
        if (delta <= 0f) return 0f
        val prev = turnPersuasionUsed[key]
        val existing = if (prev != null && prev.first == turn) prev.second else 0f
        val next = (existing + delta).coerceAtMost(PersuasionEngine.MAX_TURN_PERSUASION_BONUS)
        turnPersuasionUsed[key] = turn to next
        return (next - existing).coerceAtLeast(0f)
    }

    @Synchronized
    fun currentTurnPersuasionBonus(key: String, turn: Int): Float {
        val prev = turnPersuasionUsed[key]
        return if (prev != null && prev.first == turn) prev.second else 0f
    }

    @Synchronized
    fun recordVerbalBluff(key: String, turn: Int, text: String) {
        verbalBluffs[key] = TrackedVerbalBluff(turn, text)
    }

    @Synchronized
    fun hasActiveVerbalBluff(key: String): Boolean = verbalBluffs.containsKey(key)

    @Synchronized
    fun consumeVerbalBluff(key: String): TrackedVerbalBluff? = verbalBluffs.remove(key)

    @Synchronized
    fun lastTradeDraftFor(key: String): ClassicTradeDraft? = lastTradeDrafts[key]

    @Synchronized
    fun setLastTradeDraft(key: String, draft: ClassicTradeDraft?) {
        if (draft == null) lastTradeDrafts.remove(key) else lastTradeDrafts[key] = draft
    }

    @Synchronized
    fun pendingProactiveDealFor(key: String, currentTurn: Int): DealDraft? {
        val scoped = pendingProactiveDeals[key] ?: return null
        if (scoped.createdTurn < currentTurn) {
            pendingProactiveDeals.remove(key)
            return null
        }
        return scoped.draft
    }

    @Synchronized
    fun setPendingProactiveDeal(key: String, draft: DealDraft?, turn: Int = 0) {
        if (draft == null) pendingProactiveDeals.remove(key)
        else pendingProactiveDeals[key] = TurnScopedDeal(draft, turn)
    }

    @Synchronized
    fun clearExpiredOnNewTurn(currentTurn: Int) {
        val expiredKeys = pendingProactiveDeals.entries.filter { it.value.createdTurn < currentTurn }.map { it.key }
        for (k in expiredKeys) pendingProactiveDeals.remove(k)
        lastTradeDrafts.clear()
        val oldPersuasion = turnPersuasionUsed.entries.filter { it.value.first < currentTurn }.map { it.key }
        for (k in oldPersuasion) turnPersuasionUsed.remove(k)
    }

    @Synchronized
    fun lastProactiveTurnFor(key: String): Int? = lastProactiveTurns[key]

    @Synchronized
    fun setLastProactiveTurn(key: String, turn: Int) {
        lastProactiveTurns[key] = turn
        if (turn > lastGlobalProactiveTurn) lastGlobalProactiveTurn = turn
    }

    @Synchronized
    fun lastGlobalProactiveTurn(): Int = lastGlobalProactiveTurn

    @Synchronized
    fun encodeCurrent(gameId: String): String {
        if (gameId != this.gameId) return ""
        val keys = (sessions.keys + trackers.keys + lastProactiveTurns.keys + chronicles.keys).distinct()
        val list = keys.mapNotNull { key ->
            val msgs = sessions[key]?.messages.orEmpty()
            val tracker = trackers[key]
            val (flat, asks) = tracker?.snapshotFlags() ?: (emptyList<Boolean>() to emptyList())
            val strikes = tracker?.hostileStrikes ?: 0
            val proTurn = lastProactiveTurns[key]
            val chron = chronicles[key].orEmpty()
            if (msgs.isEmpty() && flat.isEmpty() && asks.isEmpty() && strikes == 0 && proTurn == null && chron.isEmpty()) null
            else SavedLeaderChat(key, msgs, flat, asks, strikes, proTurn, chron)
        }
        val encoded = ChatSnapshotCodec.encode(list)
        loadedData = encoded
        return encoded
    }
}
