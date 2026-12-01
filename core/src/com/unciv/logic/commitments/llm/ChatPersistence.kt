package com.unciv.logic.commitments.llm

import com.unciv.logic.commitments.CommitmentSnapshotCodec
import com.unciv.logic.commitments.roboHash

/**
 * Serialises and restores chat transcripts, diplomatic chronicle milestones, manipulation-tracker history,
 * and proactive-proposal cooldowns per leader pair into a single versioned string (`GameInfo.chatData`),
 * remaining backwards-compatible with `CHAT_V1` saves.
 */
data class SavedLeaderChat(
    val key: String,
    val messages: List<ChatSession.Message>,
    val recentFlatteries: List<Boolean> = emptyList(),
    val recentFlatteryAsks: List<Boolean> = emptyList(),
    val hostileStrikes: Int = 0,
    val lastProactiveTurn: Int? = null,
    val chronicle: List<String> = emptyList()
) {
    override fun hashCode(): Int = roboHash(
        key, messages, recentFlatteries, recentFlatteryAsks, hostileStrikes, lastProactiveTurn, chronicle
    )
}

object ChatSnapshotCodec {
    private const val VERSION = "CHAT_V1"
    private const val MAX_SAVED_MESSAGES_PER_PAIR = 24
    const val MAX_CHRONICLE_ENTRIES_PER_PAIR = 8

    fun encode(chats: Collection<SavedLeaderChat>): String = buildString {
        if (chats.isEmpty()) return ""
        appendLine(VERSION)
        for (chat in chats) {
            val escKey = CommitmentSnapshotCodec.esc(chat.key)
            val flatStr = chat.recentFlatteries.joinToString(",") { if (it) "1" else "0" }
            val askStr = chat.recentFlatteryAsks.joinToString(",") { if (it) "1" else "0" }
            val proTurn = chat.lastProactiveTurn?.toString() ?: ""
            appendLine("T|$escKey|$flatStr|$askStr|${chat.hostileStrikes}|$proTurn")
            for (msg in chat.messages.takeLast(MAX_SAVED_MESSAGES_PER_PAIR)) {
                val role = if (msg.fromPlayer) "P" else "L"
                appendLine("M|$escKey|$role|${CommitmentSnapshotCodec.esc(msg.text)}")
            }
            for (entry in chat.chronicle.takeLast(MAX_CHRONICLE_ENTRIES_PER_PAIR)) {
                appendLine("E|$escKey|${CommitmentSnapshotCodec.esc(entry)}")
            }
        }
    }

    fun decode(text: String): List<SavedLeaderChat> {
        if (text.isBlank()) return emptyList()
        val lines = text.lines().filter { it.isNotBlank() }
        if (lines.firstOrNull() != VERSION) return emptyList()

        val messagesByKey = LinkedHashMap<String, MutableList<ChatSession.Message>>()
        val chronicleByKey = HashMap<String, MutableList<String>>()
        val flatteriesByKey = HashMap<String, List<Boolean>>()
        val asksByKey = HashMap<String, List<Boolean>>()
        val strikesByKey = HashMap<String, Int>()
        val proactiveTurnsByKey = HashMap<String, Int?>()

        for (line in lines.drop(1)) {
            val parts = line.split('|')
            when (parts.firstOrNull()) {
                "T" -> if (parts.size >= 4) {
                    val key = CommitmentSnapshotCodec.unesc(parts[1])
                    if (!messagesByKey.containsKey(key)) messagesByKey[key] = ArrayList()
                    flatteriesByKey[key] = parseBits(parts[2])
                    asksByKey[key] = parseBits(parts[3])
                    strikesByKey[key] = parts.getOrNull(4)?.toIntOrNull() ?: 0
                    proactiveTurnsByKey[key] = parts.getOrNull(5)?.takeIf { it.isNotBlank() }?.toIntOrNull()
                }
                "M" -> if (parts.size >= 4) {
                    val key = CommitmentSnapshotCodec.unesc(parts[1])
                    val fromPlayer = parts[2] == "P"
                    val msgText = CommitmentSnapshotCodec.unesc(parts[3])
                    messagesByKey.getOrPut(key) { ArrayList() }.add(ChatSession.Message(fromPlayer, msgText))
                }
                "E" -> if (parts.size >= 3) {
                    val key = CommitmentSnapshotCodec.unesc(parts[1])
                    if (!messagesByKey.containsKey(key)) messagesByKey[key] = ArrayList()
                    val entry = CommitmentSnapshotCodec.unesc(parts[2])
                    if (entry.isNotBlank()) {
                        chronicleByKey.getOrPut(key) { ArrayList() }.add(entry)
                    }
                }
            }
        }
        return messagesByKey.map { (key, msgs) ->
            SavedLeaderChat(
                key = key,
                messages = msgs,
                recentFlatteries = flatteriesByKey[key].orEmpty(),
                recentFlatteryAsks = asksByKey[key].orEmpty(),
                hostileStrikes = strikesByKey[key] ?: 0,
                lastProactiveTurn = proactiveTurnsByKey[key],
                chronicle = chronicleByKey[key].orEmpty().takeLast(MAX_CHRONICLE_ENTRIES_PER_PAIR)
            )
        }
    }

    private fun parseBits(s: String): List<Boolean> =
        if (s.isBlank()) emptyList() else s.split(',').map { it == "1" }
}
