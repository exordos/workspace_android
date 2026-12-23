package com.exordos.workspace.modules.chatchannels

import android.icu.text.Collator
import android.icu.text.RuleBasedCollator
import com.exordos.workspace.data.ChatSortMode
import com.exordos.workspace.data.WorkspaceDateTime
import com.exordos.workspace.data.uio.FolderItemUIO
import com.exordos.workspace.data.uio.LastMessageUIO
import com.exordos.workspace.data.uio.StreamUIO
import com.exordos.workspace.data.uio.TopicUIO
import com.exordos.workspace.data.uio.UserUIO
import java.time.Instant
import java.time.format.DateTimeParseException
import java.time.temporal.ChronoUnit
import java.util.Locale

internal val StreamUIO.isDirectChat: Boolean
    get() = isPrivate && !directUserUuid.isNullOrBlank()

private fun String?.timestamp(): Instant? = try {
    this?.let(WorkspaceDateTime::parse)
} catch (_: DateTimeParseException) {
    null
}

private enum class TopicGroup { OPEN, MUTED, DONE }

private fun TopicUIO.group(parent: String): TopicGroup = when {
    isDone -> TopicGroup.DONE
    notificationMode == "mute" || (notificationMode == "default" && parent == "muted") -> TopicGroup.MUTED
    else -> TopicGroup.OPEN
}

internal fun orderTopics(
    topics: List<TopicUIO>,
    parent: String,
    mode: ChatSortMode,
    times: Map<String, Instant?>,
): List<TopicUIO> {
    val activity = topics.associate { it.uuid to (times[it.lastMessageUuid] ?: it.updatedAt.timestamp()) }
    return topics.sortedWith(
        compareBy<TopicUIO> { it.group(parent) }
            .thenByDescending { mode == ChatSortMode.UNREAD_FIRST && it.group(parent) == TopicGroup.OPEN && it.activeUnreadCount > 0 }
            .thenByDescending { activity[it.uuid] }
    )
}

internal data class ChatActivity(val unread: Boolean, val time: Instant?)

// Only the sort keys are frozen on completion. Badges, previews and pin changes stay live.
internal data class CompletionHold(
    val completed: Set<String>,
    val heads: Map<String, String?>,
    val streamHead: String?,
    val streamHeadAt: Instant?,
)

internal data class SidebarChat(
    val stream: StreamUIO,
    val title: String,
    val topics: List<TopicUIO>,
    val fullyMuted: Boolean,
    val inactive: Boolean,
    val lastMessageAt: Instant?,
    val activity: ChatActivity,
    val hold: CompletionHold?,
)

private fun SidebarChat.holdAfterCompletion(
    topics: List<TopicUIO>,
    parent: String,
    times: Map<String, Instant?>,
): CompletionHold? {
    if (hold == null && topics.none { it.isDone }) return null
    val before = this.topics.associateBy { it.uuid }
    val completed = topics.filter { it.isDone && before[it.uuid]?.group(stream.notificationMode) == TopicGroup.OPEN }
    if (completed.isEmpty() && hold == null) return null
    val ids = hold?.completed.orEmpty() + completed.map { it.uuid }
    if (!topics.filter { it.isDone }.map { it.uuid }.containsAll(ids)) return null

    val streamHead = if (hold == null) stream.lastMessageUuid else hold.streamHead
    // A muted head may be newer than the visible activity. Its preview can
    // leave the catalog on completion, so retain its time for this hold.
    val streamHeadAt = times[streamHead] ?: if (hold == null) lastMessageAt else hold.streamHeadAt
    val threshold = maxOf(activity.time ?: Instant.MIN, streamHeadAt ?: Instant.MIN)
    val heads = (hold?.heads ?: before.mapValues { it.value.lastMessageUuid }).toMutableMap()
    for (topic in topics) {
        val head = topic.lastMessageUuid
        if (topic.group(parent) != TopicGroup.OPEN) {
            heads[topic.uuid] = head
        } else if (head != null && head != heads[topic.uuid] && (times[head] ?: continue) >= threshold) {
            return null
        }
    }
    return CompletionHold(ids, heads, streamHead, streamHeadAt)
}

internal fun sidebarChats(
    streams: List<StreamUIO>,
    topics: List<TopicUIO>,
    messages: Collection<LastMessageUIO>,
    mode: ChatSortMode,
    users: Map<String, UserUIO> = emptyMap(),
    ownUuid: String? = null,
    previous: Map<String, SidebarChat> = emptyMap(),
    now: Instant = Instant.now(),
): Map<String, SidebarChat> {
    val byStream = topics.groupBy { it.streamUuid }
    val times = messages.associate { it.uuid to it.createdAt.timestamp() }
    val cutoff = now.minus(180, ChronoUnit.DAYS)
    return streams.filterNot {
        it.isArchived || (it.isDirectChat && it.directUserUuid == ownUuid)
    }.associate { stream ->
        val parent = stream.notificationMode
        val rows = byStream[stream.uuid].orEmpty()
        val fullyMuted = parent == "muted" && rows.none {
            it.notificationMode == "unmute" || it.notificationMode == "follow"
        }
        val head = stream.lastMessageUuid
        val lastAt = times[head]
        val inactive = if (parent == "muted") fullyMuted else {
            !stream.isDirectChat && (stream.updatedAt.timestamp() ?: Instant.MAX) <= cutoff &&
                (head == null || (lastAt ?: Instant.MAX) <= cutoff)
        }
        val old = previous[stream.uuid]
        val hold = if (mode == ChatSortMode.ALPHABETICAL) null else old?.holdAfterCompletion(rows, parent, times)
        val activity = if (hold != null && old != null) old.activity else {
            val active = rows.filter { it.group(parent) == TopicGroup.OPEN }
            val time = when {
                head == null -> stream.createdAt.timestamp() ?: stream.updatedAt.timestamp()
                !fullyMuted && rows.any { it.lastMessageUuid == head && it.group(parent) != TopicGroup.OPEN } ->
                    active.mapNotNull { times[it.lastMessageUuid] }.maxOrNull()
                else -> lastAt
            }
            ChatActivity(active.any { it.activeUnreadCount > 0 }, time)
        }
        stream.uuid to SidebarChat(
            stream, chatDisplayName(stream, users[stream.directUserUuid]),
            orderTopics(rows, parent, mode, times), fullyMuted, inactive, lastAt, activity, hold,
        )
    }
}

internal data class FolderChat(val chat: SidebarChat, val item: FolderItemUIO?) {
    val pinned get() = item?.pinnedAt != null
    val active get() = item?.activeUnreadCount ?: chat.stream.activeUnreadCount
    val passive get() = item?.passiveUnreadCount ?: chat.stream.passiveUnreadCount
    fun collapsed(selected: String?) = !pinned && chat.stream.uuid != selected && chat.inactive
}

internal fun orderFolder(
    chats: Map<String, SidebarChat>,
    items: List<FolderItemUIO>,
    allChats: Boolean,
    mode: ChatSortMode,
    locale: Locale,
): List<FolderChat> {
    val membership = items.associateBy { it.streamUuid }
    val rows = if (allChats) chats.values else membership.keys.mapNotNull(chats::get)
    val groups = compareByDescending<FolderChat> { it.pinned }.thenBy { it.chat.fullyMuted }
    val order = if (mode == ChatSortMode.ALPHABETICAL) {
        val collator = Collator.getInstance(locale).apply {
            strength = Collator.PRIMARY
            if (this is RuleBasedCollator) setNumericCollation(true)
        }
        groups.thenComparator { a, b -> collator.compare(a.chat.title, b.chat.title) }
            .thenBy { it.chat.stream.uuid }
    } else {
        groups.thenByDescending { mode == ChatSortMode.UNREAD_FIRST && !it.chat.fullyMuted && it.chat.activity.unread }
            .thenByDescending { it.chat.activity.time }
            .thenBy(nullsLast()) { it.item?.orderIndex }
    }
    return rows.map { FolderChat(it, membership[it.stream.uuid]) }.sortedWith(order)
}
