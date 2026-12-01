package com.unciv.ui.screens.diplomacyscreen

import com.badlogic.gdx.Gdx
import com.badlogic.gdx.Input
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.math.Rectangle
import com.badlogic.gdx.scenes.scene2d.Stage
import com.badlogic.gdx.scenes.scene2d.ui.Cell
import com.badlogic.gdx.scenes.scene2d.ui.Label
import com.badlogic.gdx.scenes.scene2d.ui.ScrollPane
import com.badlogic.gdx.scenes.scene2d.ui.Table
import com.badlogic.gdx.scenes.scene2d.ui.TextButton
import com.badlogic.gdx.scenes.scene2d.ui.Value
import com.badlogic.gdx.utils.Align
import com.unciv.logic.civilization.Civilization
import com.unciv.logic.commitments.DealDraft
import com.unciv.logic.commitments.llm.ChatPromptBuilder
import com.unciv.logic.commitments.llm.ChatSession
import com.unciv.logic.commitments.llm.ClassicTradeAssessment
import com.unciv.logic.commitments.llm.ManipulationSignal
import com.unciv.logic.commitments.llm.MessageToneAnalysis
import com.unciv.logic.commitments.llm.MobileModelSpec
import com.unciv.logic.event.EventBus
import com.unciv.logic.negotiation.ChatStore
import com.unciv.logic.negotiation.LeaderProfiles
import com.unciv.logic.negotiation.LlmSettings
import com.unciv.logic.negotiation.PreparedChatTurn
import com.unciv.logic.trade.Trade
import com.unciv.ui.components.extensions.addSeparator
import com.unciv.ui.components.extensions.disable
import com.unciv.ui.components.extensions.enable
import com.unciv.ui.components.extensions.toLabel
import com.unciv.ui.components.extensions.toTextButton
import com.unciv.ui.components.input.keyShortcuts
import com.unciv.ui.components.input.onClick
import com.unciv.ui.components.widgets.UncivTextField
import com.unciv.ui.popups.Popup
import com.unciv.ui.screens.basescreen.BaseScreen
import com.unciv.ui.screens.basescreen.UncivStage
import com.unciv.utils.Concurrency
import com.unciv.utils.launchOnGLThread
import com.unciv.utils.withGLContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal class ChatTable(
    private val diplomacyScreen: DiplomacyScreen,
    private val aiCiv: Civilization
) : Table(BaseScreen.skin) {
    private val humanCiv = diplomacyScreen.viewingCiv
    private val negotiation = humanCiv.gameInfo.negotiation
    private val session: ChatSession = negotiation.chatWith(aiCiv, humanCiv)
    private val leaderName = aiCiv.nation.leaderName.ifEmpty { aiCiv.civName }
    private val pairKey = "${aiCiv.civID}>${humanCiv.civID}"

    private val chatWidth: Float = diplomacyScreen.rightSideLabelWidth()
        .takeIf { it >= 280f }
        ?.coerceIn(300f, MAX_CHAT_WIDTH)
        ?: DEFAULT_CHAT_WIDTH

    private val transcriptTable = Table().apply { defaults().pad(4f).left() }
    private val scrollPane = ScrollPane(transcriptTable, BaseScreen.skin).apply {
        setFadeScrollBars(false)
        setScrollingDisabled(true, false)
    }
    private val modelLabel = "AI: ${LlmSettings.statusDescription()}".toLabel(fontColor = Color.GRAY, fontSize = 13)
    private val treatyStripLabel = negotiation.activeTreatySummary(aiCiv, humanCiv).toLabel(fontColor = Color.GOLD, fontSize = 13)
    private val titleLabel: Label = "Talking with [$leaderName]".toLabel(fontSize = 22)
    private val dealCardWrapper = Table()
    private val quickPromptInner = Table().apply { defaults().pad(2f) }
    private val quickPromptScroll = ScrollPane(quickPromptInner, BaseScreen.skin).apply {
        setFadeScrollBars(false)
        setScrollingDisabled(false, true)
    }
    private val quickPromptButtons = ArrayList<TextButton>()
    private val input = UncivTextField("Say something or tap a ⚡ quick prompt")
    private val sendButton = "Send".toTextButton()
    private val bottomRow = Table().apply { defaults().pad(5f) }

    private val modelLabelCell: Cell<Label>
    private val treatyStripCell: Cell<Label>
    private val scrollPaneCell: Cell<ScrollPane>
    private val quickPromptCell: Cell<ScrollPane>
    private val bottomRowCell: Cell<Table>

    private val events = EventBus.EventReceiver()
    private var lastVisibleArea: Rectangle =
        (diplomacyScreen.stage as? UncivStage)?.lastKnownVisibleArea?.let { Rectangle(it) }
            ?: Rectangle(0f, 0f, diplomacyScreen.stage.width.takeIf { it > 0f } ?: 800f, diplomacyScreen.stage.height.takeIf { it > 0f } ?: 600f)

    private var waitingForReply = false
    private var streamingReplyLabel: Label? = null
    private var activePonderingPrefix: String? = null
    private var lastSelectedChipText: String? = null
    private var pendingDeal: DealDraft? = null
    private var pendingClassicTrade: Trade? = null
    private var pendingClassicAccepted: Boolean = false
    private val latestTurnNotices = ArrayList<Pair<String, Color>>()
    private val lastStreamUiUpdateMs = AtomicLong(0L)

    init {
        top()
        pad(DEFAULT_PAD)
        add(titleLabel).colspan(2).row()
        modelLabelCell = add(modelLabel).colspan(2).padBottom(2f)
        row()
        treatyStripCell = add(treatyStripLabel).colspan(2).padBottom(4f)
        row()
        addSeparator()
        scrollPaneCell = add(scrollPane).colspan(2).width(chatWidth).minHeight(MIN_SCROLL_HEIGHT).expandY().fillY().padTop(4f)
        row()
        add(dealCardWrapper).colspan(2).width(chatWidth).padTop(4f).row()
        quickPromptCell = add(quickPromptScroll).colspan(2).width(chatWidth).height(QUICK_PROMPT_HEIGHT).padTop(4f)
        row()
        add(input).width(chatWidth - SEND_BUTTON_WIDTH - 10f).padTop(5f)
        add(sendButton).width(SEND_BUTTON_WIDTH).padLeft(10f).padTop(5f).row()

        bottomRow.add("Back".toTextButton().apply {
            onClick { diplomacyScreen.updateRightSide(aiCiv) }
        })
        bottomRow.add("AI Model Setup".toTextButton().apply {
            onClick { openModelSetupPopup() }
        })
        bottomRowCell = add(bottomRow).colspan(2).padTop(6f)
        row()

        for (outboxLine in negotiation.drainOutboxLinesFor(aiCiv, humanCiv)) {
            session.addLeaderInitiative(outboxLine)
        }
        ChatStore.pendingProactiveDealFor(pairKey, humanCiv.gameInfo.turns)?.let { proactive ->
            pendingDeal = proactive
            ChatStore.setPendingProactiveDeal(pairKey, null)
        }
        if (negotiation.isAudienceEndedForTurn(aiCiv, humanCiv)) {
            lockAudienceForTurn()
        }
        sendButton.onClick { send() }
        input.keyShortcuts.add(Input.Keys.ENTER) { send() }

        events.receive(UncivStage.VisibleAreaChanged::class) {
            applyVisibleArea(it.visibleArea)
        }

        rebuildQuickPromptBar()
        refresh()
        applyVisibleArea(lastVisibleArea)

        val (initProfile, initFacts) = negotiation.chatContext(aiCiv, humanCiv)
        val staticSystemPrompt = ChatPromptBuilder.systemPrompt(initProfile, initFacts)

        Concurrency.run("Warmup & Pre-Prefill local LLM") {
            if (LlmSettings.isUsingOnDevice() && !LlmSettings.modelManager.hasAnyDownloadedModel()) {
                launchOnGLThread {
                    modelLabel.setText("AI: Downloading ⚡ LFM2.5 1.2B fallback (~730 MB)...")
                }
                LlmSettings.ensureFastestFallbackDownloadedIfNone { doneMb, totalMb ->
                    launchOnGLThread {
                        modelLabel.setText("AI: Downloading ⚡ LFM2.5 ($doneMb / $totalMb MB)...")
                    }
                }
            }
            LlmSettings.warmUpBackgroundModel()
            LlmSettings.prePrefillSystemPrompt(staticSystemPrompt)
            launchOnGLThread {
                modelLabel.setText("AI: ${LlmSettings.statusDescription()}")
            }
        }
    }

    override fun setStage(newStage: Stage?) {
        super.setStage(newStage)
        if (newStage == null) {
            // Do NOT reset orientation here — setStage(null) fires during LibGDX screen recreation on rotation.
            events.stopReceiving()
        }
    }

    private fun rebuildQuickPromptBar() {
        quickPromptInner.clear()
        quickPromptButtons.clear()
        val atWar = aiCiv.isAtWarWith(humanCiv)
        val rivalName = humanCiv.getKnownCivs()
            .firstOrNull { it.isMajorCiv() && !it.isDefeated() && it != aiCiv }
            ?.civName

        val chips: List<Pair<String, String>> = if (atWar) {
            listOf(
                "⚡ Make Peace" to "Let us make peace and end this war.",
                "⚡ Peace + Gold" to "I offer peace if you pay 100 gold.",
                "⚡ Demand Surrender" to "Surrender now and pay 200 gold for peace."
            )
        } else {
            buildList {
                add("⚡ Non-Aggression" to "Let us sign a Non-Aggression Pact for 30 turns.")
                add("⚡ Offer Trade" to "What will you offer for my luxury resources?")
                add("⚡ Open Borders" to "I offer Open Borders for your Open Borders.")
                add("⚡ Border Warning" to "Move your troops away from my borders.")
                if (rivalName != null) {
                    add("⚡ Ask: $rivalName" to "What do you think of $rivalName?")
                    add("⚡ Joint War" to "Will you join me in war against $rivalName?")
                }
            }
        }

        for ((label, promptText) in chips) {
            val btn = label.toTextButton().apply {
                if (waitingForReply || negotiation.isAudienceEndedForTurn(aiCiv, humanCiv)) disable()
                onClick {
                    if (waitingForReply) return@onClick
                    lastSelectedChipText = promptText
                    input.text = promptText
                    input.cursorPosition = promptText.length
                    diplomacyScreen.stage.keyboardFocus = input
                }
            }
            quickPromptButtons += btn
            quickPromptInner.add(btn).padRight(4f)
        }
    }

    private fun setChipsEnabled(enabled: Boolean) {
        for (btn in quickPromptButtons) {
            if (enabled) btn.enable() else btn.disable()
        }
    }

    private fun applyVisibleArea(visibleArea: Rectangle) {
        lastVisibleArea = Rectangle(visibleArea)
        val stageHeight = diplomacyScreen.stage.height.takeIf { it > 0f } ?: 600f
        val keyboardInset = visibleArea.y.coerceAtLeast(0f)
        val topInset = (stageHeight - (visibleArea.y + visibleArea.height)).coerceAtLeast(0f)
        val keyboardOpen = keyboardInset > KEYBOARD_OPEN_THRESHOLD

        padTop(topInset + if (keyboardOpen) 4f else DEFAULT_PAD)
        padBottom(keyboardInset + if (keyboardOpen) 6f else DEFAULT_PAD)

        modelLabel.isVisible = !keyboardOpen
        treatyStripLabel.isVisible = !keyboardOpen
        quickPromptScroll.isVisible = !keyboardOpen
        bottomRow.isVisible = !keyboardOpen

        if (keyboardOpen) {
            modelLabelCell.height(0f).padBottom(0f)
            treatyStripCell.height(0f).padBottom(0f)
            quickPromptCell.height(0f).padTop(0f)
            bottomRowCell.height(0f).padTop(0f)
        } else {
            modelLabelCell.height(Value.prefHeight).padBottom(2f)
            treatyStripCell.height(Value.prefHeight).padBottom(4f)
            quickPromptCell.height(QUICK_PROMPT_HEIGHT).padTop(4f)
            bottomRowCell.height(Value.prefHeight).padTop(6f)
        }

        val hasCard = pendingDeal != null || pendingClassicTrade != null
        val visibleHeight = visibleArea.height.takeIf { it > 0f } ?: stageHeight
        val chromeHeight = if (keyboardOpen) KEYBOARD_OPEN_CHROME_HEIGHT else NORMAL_CHROME_HEIGHT
        val cardHeight = if (hasCard) DEAL_CARD_ESTIMATED_HEIGHT else 0f
        val availableForScroll = (visibleHeight - chromeHeight - cardHeight)
            .coerceAtLeast(MIN_SCROLL_HEIGHT)
        scrollPaneCell.height(availableForScroll)

        invalidateHierarchy()
        diplomacyScreen.rightSideTable.invalidateHierarchy()
        layout()
        scrollToEnd()
    }

    private fun lockAudienceForTurn() {
        input.isDisabled = true
        input.messageText = "Audience ended by $leaderName until next turn."
        sendButton.disable()
        setChipsEnabled(false)
        pendingDeal = null
        pendingClassicTrade = null
    }

    private fun send() {
        val text = input.text.trim()
        if (text.isEmpty() || waitingForReply || negotiation.isAudienceEndedForTurn(aiCiv, humanCiv)) return
        val isUneditedChip = lastSelectedChipText != null && text == lastSelectedChipText
        lastSelectedChipText = null
        input.text = ""
        pendingDeal = null
        pendingClassicTrade = null
        latestTurnNotices.clear()
        activePonderingPrefix = null
        session.say(text)
        negotiation.saveChatData()

        if (isUneditedChip) {
            val hybrid = negotiation.buildInstantHybridReply(aiCiv, humanCiv, text)
            applyTurnResult(hybrid.prepared, ChatSession.Reply.Said(hybrid.replyText))
            return
        }

        waitingForReply = true
        sendButton.disable()
        setChipsEnabled(false)
        refresh()

        val semCtx = negotiation.captureSemanticContext(aiCiv, humanCiv, text)
        val previewProfile = LeaderProfiles.of(aiCiv, humanCiv, text)
        val ponderingChoices = previewProfile.ponderingLines
        val firstTokenArrived = AtomicBoolean(false)
        val turnDone = AtomicBoolean(false)

        if (ponderingChoices.isNotEmpty()) {
            val chosenPondering = ponderingChoices[session.messages.size % ponderingChoices.size]
            Thread {
                try {
                    Thread.sleep(PONDERING_DELAY_MS)
                    if (!firstTokenArrived.get() && !turnDone.get()) {
                        Gdx.app?.postRunnable {
                            if (!firstTokenArrived.get() && !turnDone.get() && waitingForReply) {
                                activePonderingPrefix = chosenPondering
                                streamingReplyLabel?.setText("$leaderName: $chosenPondering")
                                scrollToEnd()
                            }
                        }
                    }
                } catch (_: Throwable) {
                }
            }.apply {
                name = "Unciv-LLM-Pondering-Timer"
                isDaemon = true
                start()
            }
        }

        Concurrency.run("Leader chat") {
            var prepared: PreparedChatTurn? = null
            var reply: ChatSession.Reply? = null
            try {
                val semanticHint = negotiation.runSemanticParserIfNeeded(semCtx)
                prepared = withGLContext {
                    negotiation.prepareChatTurn(aiCiv, humanCiv, text, semanticHint)
                }
                val p = prepared
                reply = session.reply(
                    profile = p.profile,
                    facts = p.facts,
                    toneNote = p.combinedToneNote,
                    proposalDirective = p.directive,
                    proposalAccepted = p.allowsAgreement,
                    onStreamText = { partial ->
                        if (partial == "\u2026") {
                            lastStreamUiUpdateMs.set(0L)
                            launchOnGLThread {
                                if (waitingForReply) {
                                    val prefix = activePonderingPrefix?.let { "$it\n" }.orEmpty()
                                    streamingReplyLabel?.setText("$leaderName: $prefix\u2026")
                                    scrollToEnd()
                                }
                            }
                        } else {
                            firstTokenArrived.set(true)
                            val now = System.currentTimeMillis()
                            if (now - lastStreamUiUpdateMs.get() >= STREAM_THROTTLE_MS) {
                                lastStreamUiUpdateMs.set(now)
                                launchOnGLThread {
                                    if (waitingForReply) {
                                        val prefix = activePonderingPrefix?.let { "$it\n" }.orEmpty()
                                        streamingReplyLabel?.setText("$leaderName: $prefix$partial")
                                        scrollToEnd()
                                    }
                                }
                            }
                        }
                    }
                )
            } catch (e: Throwable) {
                reply = ChatSession.Reply.Failed("Chat error: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                turnDone.set(true)
                launchOnGLThread {
                    waitingForReply = false
                    activePonderingPrefix = null
                    streamingReplyLabel = null
                    applyTurnResult(prepared, reply)
                }
            }
        }
    }

    private fun applyTurnResult(p: PreparedChatTurn?, rawReply: ChatSession.Reply?) {
        var finalReply = rawReply
        if (finalReply is ChatSession.Reply.Failed && finalReply.reason.contains("nothing usable", ignoreCase = true) && p != null) {
            val fallback = ChatSession.inCharacterFallback(p.profile, session.messages.size, p.allowsAgreement)
            session.addLeaderInitiative(fallback)
            finalReply = ChatSession.Reply.Said(fallback)
        }

        if (p != null) {
            describeToneConsequence(p.tone, p.denouncedNow)?.let { latestTurnNotices += it to Color.GOLD }
            p.persuasion?.uiNotice?.let { notice ->
                val color = if (p.persuasion.backfired) Color.SALMON else Color.CYAN
                latestTurnNotices += notice to color
            }
            p.deceitCalledOutNotice?.let { latestTurnNotices += it to Color.LIME }
            p.intelReport?.uiNotice?.let { latestTurnNotices += it to Color.GOLD }
        }

        if (finalReply is ChatSession.Reply.Said && finalReply.trackedVerbalBluff) {
            ChatStore.recordVerbalBluff(pairKey, humanCiv.gameInfo.turns, finalReply.text)
            latestTurnNotices += "[Unbound Verbal Promise Tracked: $leaderName agreed verbally without signing a formal treaty - they may be bluffing! Ask for a formal deal or call out their deceit later.]" to Color.ORANGE
        }

        modelLabel.setText("AI: ${LlmSettings.statusDescription()}")
        treatyStripLabel.setText(negotiation.activeTreatySummary(aiCiv, humanCiv))
        diplomacyScreen.updateLeftSideTable(aiCiv)
        negotiation.saveChatData()

        if (p?.tone?.walkedOut == true || negotiation.isAudienceEndedForTurn(aiCiv, humanCiv)) {
            lockAudienceForTurn()
        } else {
            sendButton.enable()
            setChipsEnabled(true)
            val acceptedDraft = p?.confirmableCommitmentDraft
            val classicTrade = p?.executableTrade
            val classicCanConfirm = p?.classicTrade is ClassicTradeAssessment.Accepted ||
                p?.classicTrade is ClassicTradeAssessment.Counteroffered
            if (acceptedDraft != null) {
                pendingDeal = acceptedDraft
                pendingClassicTrade = null
            } else if (classicTrade != null) {
                pendingClassicTrade = classicTrade
                pendingClassicAccepted = classicCanConfirm
                pendingDeal = null
            }
        }
        rebuildQuickPromptBar()
        refresh(failure = (finalReply as? ChatSession.Reply.Failed)?.reason)
    }

    private fun refresh(failure: String? = null) {
        transcriptTable.clear()
        streamingReplyLabel = null
        for (message in session.messages) {
            addLine(if (message.fromPlayer) "You" else leaderName, message.text, message.fromPlayer)
        }
        for ((notice, color) in latestTurnNotices) {
            addLine("", notice, fromPlayer = false, color = color)
        }
        if (waitingForReply) {
            val placeholder = activePonderingPrefix ?: "\u2026"
            streamingReplyLabel = addLine(leaderName, placeholder, false)
        }
        if (failure != null) addLine("", "($failure)", false, Color.GRAY)
        rebuildDealCard()
        applyVisibleArea(lastVisibleArea)
        Concurrency.run("Scroll chat") { launchOnGLThread { scrollToEnd() } }
    }

    private fun rebuildDealCard() {
        dealCardWrapper.clear()
        val draft = pendingDeal
        val trade = pendingClassicTrade
        if (draft != null) {
            buildCommitmentCard(draft)
        } else if (trade != null) {
            buildClassicTradeCard(trade, pendingClassicAccepted)
        }
    }

    private fun buildCommitmentCard(draft: DealDraft) {
        val card = Table(BaseScreen.skin).apply { defaults().pad(4f).left() }
        card.add("Proposed Commitment Deal (ready to confirm):".toLabel(fontColor = Color.GOLD, fontSize = 16)).colspan(3).row()
        for (item in draft.items) {
            val bullet = "- ${item.describe()}".toLabel(fontColor = Color.LIGHT_GRAY, fontSize = 14)
            bullet.wrap = true
            card.add(bullet).width(chatWidth - 40f).colspan(3).row()
        }
        val confirmBtn = "Confirm Deal".toTextButton().apply {
            onClick {
                val ok = negotiation.confirmChatDeal(draft)
                pendingDeal = null
                latestTurnNotices.clear()
                latestTurnNotices += (if (ok) "Deal confirmed and now active." else "The deal has expired or could not be activated.") to Color.GOLD
                treatyStripLabel.setText(negotiation.activeTreatySummary(aiCiv, humanCiv))
                refresh()
            }
        }
        val refuseBtn = "Refuse".toTextButton().apply {
            onClick {
                pendingDeal = null
                negotiation.refuseChatDeal(aiCiv, humanCiv)
                latestTurnNotices.clear()
                latestTurnNotices += "Proposal refused." to Color.GOLD
                refresh()
            }
        }
        val cancelBtn = "Dismiss".toTextButton().apply {
            onClick {
                pendingDeal = null
                refresh()
            }
        }
        card.add(confirmBtn).padRight(8f)
        card.add(refuseBtn).padRight(8f)
        card.add(cancelBtn).row()
        dealCardWrapper.add(card).width(chatWidth)
    }

    private fun buildClassicTradeCard(trade: Trade, canConfirmImmediately: Boolean) {
        val card = Table(BaseScreen.skin).apply { defaults().pad(4f).left() }
        val title = if (canConfirmImmediately) "Agreed Trade Terms:" else "Staged Trade Terms (not yet acceptable):"
        card.add(title.toLabel(fontColor = Color.GOLD, fontSize = 16)).colspan(3).row()
        val summary = negotiation.describeHumanSideTrade(trade, humanCiv.civName, aiCiv.civName)
            .toLabel(fontColor = Color.LIGHT_GRAY, fontSize = 14)
        summary.wrap = true
        card.add(summary).width(chatWidth - 40f).colspan(3).row()

        if (canConfirmImmediately) {
            val confirmBtn = "Confirm Trade".toTextButton().apply {
                onClick {
                    val ok = negotiation.executeAcceptedTrade(aiCiv, humanCiv, trade)
                    pendingClassicTrade = null
                    latestTurnNotices.clear()
                    latestTurnNotices += (if (ok) "Trade completed." else "The trade is no longer valid.") to Color.GOLD
                    treatyStripLabel.setText(negotiation.activeTreatySummary(aiCiv, humanCiv))
                    diplomacyScreen.updateLeftSideTable(aiCiv)
                    refresh()
                }
            }
            card.add(confirmBtn).padRight(8f)
        }
        val openTableBtn = "Open in Trade Table".toTextButton().apply {
            onClick {
                val table = diplomacyScreen.setTrade(aiCiv)
                table.tradeView.setStagedTrade(trade)
                table.offerColumnsTable.update()
                table.enableOfferButton(true)
            }
        }
        val cancelBtn = "Cancel".toTextButton().apply {
            onClick {
                pendingClassicTrade = null
                refresh()
            }
        }
        card.add(openTableBtn).padRight(8f)
        card.add(cancelBtn).row()
        dealCardWrapper.add(card).width(chatWidth)
    }

    private fun describeToneConsequence(tone: MessageToneAnalysis, denouncedNow: Boolean = false): String? {
        if (tone.opinionDelta == 0f && !tone.walkedOut && !denouncedNow) return null
        val deltaInt = tone.opinionDelta.toInt()
        val signed = if (deltaInt >= 0) "+$deltaInt" else "$deltaInt"
        if (tone.walkedOut) {
            val denounceText = if (denouncedNow) " $leaderName has publicly DENOUNCED your civilization!" else ""
            return "[AUDIENCE TERMINATED ($signed opinion): $leaderName stormed out over your repeated insults!$denounceText]"
        }
        return when (tone.manipulation) {
            ManipulationSignal.FalseOffer ->
                "[Diplomatic penalty ($signed opinion): Caught offering wealth or resources you do not possess — ${tone.falseOfferReasons.joinToString("; ")}]"
            ManipulationSignal.BrownNosing ->
                "[Diplomatic penalty ($signed opinion): Leader detected manipulative flattery / brown-nosing]"
            ManipulationSignal.Hypocrisy ->
                "[Diplomatic penalty ($signed opinion): Praise contradicted your hostile diplomatic record]"
            ManipulationSignal.FabricatedClaim ->
                "[Diplomatic penalty ($signed opinion): Claimed a past offer or promise that never happened]"
            ManipulationSignal.None ->
                if (tone.opinionDelta < 0f) {
                    val warning = if (tone.hostileStrikes == 2) " — one more insult will terminate this audience!" else ""
                    "[Diplomatic penalty ($signed opinion): Insulting or threatening language (strike ${tone.hostileStrikes}/3)$warning]"
                } else "[Diplomatic bonus ($signed opinion): Respectful demeanour]"
        }
    }

    private fun openModelSetupPopup() {
        val popup = Popup(diplomacyScreen)
        popup.addGoodSizedLabel("On-Device AI Model Setup (Runs 100% Locally)", size = 20).colspan(2).row()
        popup.addGoodSizedLabel("Active: ${LlmSettings.statusDescription()}", size = 13).colspan(2).padBottom(4f).row()
        popup.addGoodSizedLabel(
            "★ Default is saved across launches. ⚡ Fastest Fallback (LFM2.5 1.2B, ~1s) runs automatically if your default is not downloaded.",
            size = 12
        ).colspan(2).padBottom(8f).row()

        val selectedDefault = LlmSettings.selectedDefaultSpec()
        val modelsToShow = MobileModelSpec.primaryCatalog() + LlmSettings.modelManager.customModels()

        for (spec in modelsToShow) {
            val downloaded = LlmSettings.modelManager.isDownloaded(spec)
            val isDefault = spec.id.equals(selectedDefault.id, ignoreCase = true)
            val isFallback = spec.id == MobileModelSpec.FASTEST_FALLBACK_ID

            val badges = buildString {
                if (isDefault) append("[★ DEFAULT] ")
                if (isFallback) append("[⚡ FASTEST FALLBACK] ")
            }
            val titleColor = if (isDefault) Color.GOLD else if (isFallback) Color.CYAN else Color.WHITE
            popup.add("$badges${spec.displayName}".toLabel(titleColor, 14)).colspan(2).left().padTop(4f).row()
            popup.add(
                "Speed: ${spec.speedLabel} | Size: ${spec.formattedSize()} | RAM: ${spec.recommendedRamGb} GB+ — ${spec.bestFor}"
                    .toLabel(Color.LIGHT_GRAY, 12)
            ).colspan(2).left().row()

            val selectText = if (isDefault) "★ Default" else "Set as ★ Default"
            val selectBtn = selectText.toTextButton().apply {
                if (isDefault) disable()
                onClick {
                    LlmSettings.selectModel(spec.ollamaTag)
                    modelLabel.setText("AI: ${LlmSettings.statusDescription()}")
                    popup.close()
                }
            }
            popup.add(selectBtn).left().pad(4f)

            if (!spec.isCustom) {
                val dlText = if (downloaded) "Downloaded (${spec.formattedSize()})" else "Download (${spec.formattedSize()})"
                val dlBtn = dlText.toTextButton().apply {
                    if (downloaded) disable()
                    onClick {
                        disable()
                        setText("Downloading...")
                        Concurrency.run("Download LLM") {
                            try {
                                LlmSettings.modelManager.download(spec) { doneMb, totalMb ->
                                    launchOnGLThread { setText("Downloading $doneMb / $totalMb MB") }
                                }
                                LlmSettings.lastAutoDownloadError = null
                                launchOnGLThread {
                                    setText("Downloaded (${spec.formattedSize()})")
                                    modelLabel.setText("AI: ${LlmSettings.statusDescription()}")
                                }
                            } catch (e: Throwable) {
                                launchOnGLThread {
                                    enable()
                                    setText("Failed: retry")
                                    latestTurnNotices += "(Model download failed: ${e.message ?: e.javaClass.simpleName})" to Color.SALMON
                                    refresh()
                                }
                            }
                        }
                    }
                }
                popup.add(dlBtn).right().pad(4f).row()
            } else {
                popup.add("Local GGUF".toLabel(Color.LIME, 12)).right().pad(4f).row()
            }
        }
        popup.addCloseButton()
        popup.open(force = true)
    }

    private fun scrollToEnd() {
        transcriptTable.invalidateHierarchy()
        scrollPane.layout()
        scrollPane.scrollPercentY = 1f
        scrollPane.updateVisualScroll()
    }

    private fun addLine(
        speaker: String,
        text: String,
        fromPlayer: Boolean,
        color: Color = if (fromPlayer) Color.SKY else Color.WHITE
    ): Label {
        val line = (if (speaker.isEmpty()) text else "$speaker: $text").toLabel(fontColor = color)
        line.wrap = true
        line.setAlignment(Align.left)
        transcriptTable.add(line).width(chatWidth - 30f).row()
        return line
    }

    companion object {
        private const val DEFAULT_CHAT_WIDTH = 520f
        private const val MAX_CHAT_WIDTH = 640f
        private const val SEND_BUTTON_WIDTH = 100f
        private const val DEFAULT_PAD = 10f
        private const val MIN_SCROLL_HEIGHT = 60f
        private const val QUICK_PROMPT_HEIGHT = 44f
        private const val KEYBOARD_OPEN_THRESHOLD = 40f
        private const val KEYBOARD_OPEN_CHROME_HEIGHT = 110f
        private const val NORMAL_CHROME_HEIGHT = 275f
        private const val DEAL_CARD_ESTIMATED_HEIGHT = 115f
        private const val PONDERING_DELAY_MS = 1_500L
        private const val STREAM_THROTTLE_MS = 60L
    }
}
