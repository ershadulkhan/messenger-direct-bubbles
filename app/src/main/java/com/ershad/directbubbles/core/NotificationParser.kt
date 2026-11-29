package com.ershad.directbubbles.core

import android.app.Notification
import android.app.PendingIntent
import android.app.Person
import android.app.RemoteInput
import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.os.Parcelable
import android.service.notification.StatusBarNotification
import com.ershad.directbubbles.sim.Simulator

/** What one notification turned out to be. */
sealed class Parsed {
    /** Chat messages for one conversation. */
    class Chat(val batch: ChatStore.Batch) : Parsed()

    /** An audio/video call (incoming, ongoing or missed). */
    class Call(
        val pkg: String,
        val person: String,
        val label: String,
        val time: Long,
        val shortcutId: String?,
        val sbnKey: String,
        val content: PendingIntent?,
        /** The caller's profile picture from the call notification (null if it has none). */
        val avatar: Bitmap? = null,
    ) : Parsed()

    /** A non-DM app notification (Instagram: new instants, follows, follow requests...). */
    class Activity(val item: ActivityItem) : Parsed()
}

/** Turns a messaging-app notification into chat messages, a call entry or an activity item. */
object NotificationParser {

    private val SKIP_CATEGORIES = setOf(
        "progress", "service", "transport", "sys", "status", "alarm",
        "reminder", "event", "promo", "recommendation", "navigation", "stopwatch",
        "location_sharing", "workout", "err"
    )

    val ACTIVITY_APPS = setOf("com.instagram.android", "com.instagram.lite")

    /** System / status texts that are not real messages. */
    private val NOISE = listOf(
        Regex("^\\d+ new messages?$", RegexOption.IGNORE_CASE),
        Regex("\\d+ messages? from \\d+ chats?", RegexOption.IGNORE_CASE),
        Regex("^checking for (new )?messages", RegexOption.IGNORE_CASE),
        Regex("whatsapp web is (currently )?active", RegexOption.IGNORE_CASE),
        Regex("^(backup|backing up|restoring|downloading|uploading|syncing|posting|sharing)\\b", RegexOption.IGNORE_CASE),
        Regex("^sending (a )?(photo|video|message|file)", RegexOption.IGNORE_CASE),
        Regex("^this message was deleted$", RegexOption.IGNORE_CASE),
    )

    /** Texts that describe a call, e.g. "Incoming voice call", "Missed video call", "2 missed calls", "Calling…". */
    private val CALL_TEXT = Regex(
        "^(\\d+\\s+)?(incoming|ongoing|missed|outgoing|unanswered)?\\s*(group\\s+)?(voice|video|audio|whatsapp|instagram)?\\s*calls?(\\s+from\\b.*)?\\s*[.…]*$" +
            "|^(calling|ringing)\\s*[.…]*$" +
            "|\\bis calling you\\b" +
            "|^(voice|video|audio) calling\\s*[.…]*$",
        RegexOption.IGNORE_CASE
    )
    private val CALLING_YOU = Regex("^(.*?)\\s+is calling you", RegexOption.IGNORE_CASE)

    /**
     * Texts that call notifications show in place of a name while a call is in progress
     * ("Tap to return to call", "Ongoing voice call", "Calling…"). They are never a person.
     */
    private val NOT_A_PERSON = Regex(
        "^(tap (here )?to (return|go back) to (the )?call|return to (the )?call|ongoing (voice |video |audio )?call|" +
            "(voice|video|audio) call in progress|call in progress|on (a )?call|in call|calling|ringing|connecting|" +
            "reconnecting|call ended|instagram|whatsapp|whatsapp business|messenger)\\s*[.…]*$",
        RegexOption.IGNORE_CASE
    )

    fun isNotAPerson(name: String): Boolean = NOT_A_PERSON.containsMatchIn(name.trim())

    /** "Family (5 messages)" -> "Family" */
    private val COUNT_SUFFIX = Regex("\\s*\\(\\d+[^)]*\\)$")


    fun isNoise(s: String): Boolean {
        val t = s.trim()
        return t.isEmpty() || NOISE.any { it.containsMatchIn(t) }
    }

    @Suppress("DEPRECATION")
    fun parse(ctx: Context, sbn: StatusBarNotification): Parsed? {
        val n = sbn.notification ?: return null
        val extras = n.extras ?: return null
        val own = sbn.packageName == ctx.packageName
        val simPkg = extras.getString(Simulator.EXTRA_SIM_PKG)
        if (own && simPkg == null) return null          // our own notifications
        val pkg = if (own && simPkg != null) simPkg else sbn.packageName

        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return null

        val plainTitle = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val plainText = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
            ?: extras.getCharSequence(Notification.EXTRA_TEXT))?.toString()?.trim().orEmpty()
        val cat = n.category

        // ---- Calls (checked before the "ongoing" filter: ringing/ongoing call notifications are ongoing) ----
        // Chat notifications (MessagingStyle) are never treated as calls, so a text like "Video call?" stays a message.
        val hasMessages = extras.getParcelableArray(Notification.EXTRA_MESSAGES)?.isNotEmpty() == true
        val callish = cat == Notification.CATEGORY_CALL || cat == "missed_call" ||
            (!hasMessages && (CALL_TEXT.containsMatchIn(plainText) || CALL_TEXT.containsMatchIn(plainTitle)))
        if (callish && !own) {
            return parseCall(ctx, pkg, plainTitle, plainText, sbn, n)
        }

        if (n.flags and (Notification.FLAG_ONGOING_EVENT or Notification.FLAG_FOREGROUND_SERVICE) != 0) return null
        if (cat != null && cat in SKIP_CATEGORIES) return null

        val reply = findReplyAction(n)
        val items = ArrayList<ChatStore.Item>()
        var isGroup = false
        val title: String?
        /** 1-to-1 chat notification that holds only MY messages (Instagram re-posts it after I reply). */
        var onlyMine = false
        var personIcon: Icon? = null

        val msgs = extras.getParcelableArray(Notification.EXTRA_MESSAGES)
        val styled = msgs != null && msgs.isNotEmpty()
        if (msgs != null && styled) {
            // MessagingStyle: exact sender + timestamp for each message.
            isGroup = extras.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION, false)
            val me = extras.getParcelable<Person>(Notification.EXTRA_MESSAGING_PERSON)
            val meName = me?.name?.toString() ?: extras.getCharSequence("android.selfDisplayName")?.toString()
            val meKey = me?.key
            var firstSender: String? = null
            for (p in msgs) {
                val b = p as? Bundle ?: continue
                var text = b.getCharSequence("text")?.toString()?.trim().orEmpty()
                // A photo (WhatsApp etc.): the message carries a content:// link to the picture.
                val mime = b.getString("type")
                @Suppress("DEPRECATION")
                val dataUri = b.getParcelable<android.net.Uri>("uri")
                val imageUri = if (dataUri != null && mime != null && mime.startsWith("image/")) dataUri else null
                if (text.isEmpty()) {
                    text = when {
                        imageUri != null -> "📷 Photo"
                        mime != null -> "📎 Attachment"
                        else -> continue
                    }
                }
                val time = b.getLong("time", sbn.postTime)
                val person = b.getParcelable<Person>("sender_person")
                val senderName = (person?.name ?: b.getCharSequence("sender"))?.toString()
                val outgoing = senderName == null ||
                    (meKey != null && person?.key == meKey) ||
                    (meName != null && senderName == meName)
                if (!outgoing) {
                    if (isNoise(text)) continue
                    if (firstSender == null) firstSender = senderName
                    if (person?.icon != null) personIcon = person.icon
                }
                items.add(
                    ChatStore.Item(
                        "$time|${senderName ?: "me"}|${text.hashCode()}", text, time, outgoing,
                        if (isGroup && !outgoing) senderName else null, false,
                        imageUri = imageUri,
                    )
                )
            }
            val convTitle = extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString()
            title = (if (isGroup) convTitle else null) ?: firstSender ?: convTitle ?: plainTitle
            // Instagram then titles the notification with MY name: never rename the chat (or take its
            // picture) from it; the person is still found by the conversation id.
            if (!isGroup && firstSender == null) onlyMine = true
        } else {
            if (reply == null && !own) {
                // Not a DM. Instagram's other notifications go to its Activity tab.
                if (pkg in ACTIVITY_APPS && plainTitle.isNotEmpty() && !isNoise(plainText)) {
                    val item = ActivityItem(pkg, plainTitle, plainText, if (n.`when` > 0) n.`when` else sbn.postTime)
                    item.contentIntent = n.contentIntent
                    val ic = n.getLargeIcon()
                    if (ic != null) item.avatar = loadIcon(ctx, ic)?.let { Avatars.circle(it, 96) }
                    return Parsed.Activity(item)
                }
                return null
            }
            if (plainTitle.isEmpty() || isNoise(plainText)) return null
            val time = if (n.`when` > 0) n.`when` else sbn.postTime
            items.add(ChatStore.Item("$time|$plainTitle|${plainText.hashCode()}", plainText, time, false, null, true))
            title = plainTitle
        }

        if (items.isEmpty() || items.none { !it.outgoing }) {
            // Only my own messages (the app echoing a reply): still refresh the live reply button.
            if (items.isEmpty()) return null
        }
        val cleanTitle = if (onlyMine) "" else title?.replace(COUNT_SUFFIX, "")?.trim()
        if (cleanTitle.isNullOrEmpty() && (onlyMine.not() || n.shortcutId.isNullOrBlank())) return null

        val idPart = n.shortcutId?.takeIf { it.isNotBlank() } ?: cleanTitle!!
        val key = "$pkg|$idPart"

        // Profile picture: read from EVERY notification, so a new profile picture shows up as soon as
        // the app's notification has it (the store only saves it when it actually changed).
        val first: Icon? = if (isGroup) (n.getLargeIcon() ?: personIcon) else (personIcon ?: n.getLargeIcon())
        val second: Icon? = if (isGroup) personIcon else n.getLargeIcon()
        var bmp: Bitmap? = first?.let { loadIcon(ctx, it) }
        if (bmp == null && second != null && second !== first) bmp = loadIcon(ctx, second)
        @Suppress("DEPRECATION")
        if (bmp == null) bmp = extras.get(Notification.EXTRA_LARGE_ICON) as? Bitmap
        val avatar: Bitmap? = if (onlyMine) null else bmp?.let { Avatars.circle(it) }

        return Parsed.Chat(
            ChatStore.Batch(
                key, pkg, cleanTitle ?: "", isGroup, own, avatar, items, reply, n.contentIntent,
                findMarkReadAction(n), sbn.key
            )
        )
    }

    private fun parseCall(ctx: Context, pkg: String, title: String, text: String, sbn: StatusBarNotification, n: Notification): Parsed? {
        val titleIsCall = CALL_TEXT.containsMatchIn(title)
        val callText: String
        var person: String
        if (titleIsCall && !CALL_TEXT.containsMatchIn(text)) {
            callText = title
            person = text
        } else {
            callText = text
            person = title
        }
        CALLING_YOU.find(callText)?.let { person = it.groupValues[1] }
        person = person.replace(COUNT_SUFFIX, "").trim()
        // Android 12+ call notifications (CallStyle) name the caller in android.callPerson, and the
        // title can be empty, the app's name, or the call text itself.
        // Instagram's call notification: title "Instagram", text = the caller's name.
        if ((person.isEmpty() || isNotAPerson(person)) && text.isNotBlank() && !isNotAPerson(text) && !CALL_TEXT.containsMatchIn(text)) {
            person = text.replace(COUNT_SUFFIX, "").trim()
        }
        if (person.isEmpty() || isNotAPerson(person) || CALL_TEXT.containsMatchIn(person)) {
            @Suppress("DEPRECATION")
            val caller = n.extras?.getParcelable<Person>("android.callPerson")?.name?.toString()?.trim()
            if (!caller.isNullOrEmpty()) person = caller
        }
        // An answered call ("Tap to return to call") that does not name the caller belongs to the call
        // that is already in that person's chat: never make a separate chat for it.
        if (person.isEmpty() || isNotAPerson(person) || CALL_TEXT.containsMatchIn(person)) {
            android.util.Log.w("NotificationParser", "call notification without a caller name: pkg=$pkg title='$title' text='$text' cat=${n.category}")
            return null
        }
        val lower = (callText + " " + title).lowercase()
        val video = lower.contains("video")
        val missed = lower.contains("missed") || lower.contains("unanswered") || n.category == "missed_call"
        val label = when {
            missed && video -> "Missed video call"
            missed -> "Missed voice call"
            video -> "Video call"
            else -> "Audio call"
        }
        // Caller's picture: the call notification's large icon (WhatsApp missed/ringing calls), or the
        // caller Person's icon (Android 12+ call style). Keeps a call-only chat's picture current too.
        @Suppress("DEPRECATION")
        val callerIcon: Icon? = n.getLargeIcon() ?: n.extras?.getParcelable<Person>("android.callPerson")?.icon
        val avatar = callerIcon?.let { loadIcon(ctx, it) }?.let { Avatars.circle(it) }
        return Parsed.Call(pkg, person, label, sbn.postTime, n.shortcutId, sbn.key, n.contentIntent, avatar)
    }

    private fun loadIcon(ctx: Context, icon: Icon): Bitmap? = try {
        icon.loadDrawable(ctx)?.let { Avatars.fromDrawable(it) }
    } catch (e: Exception) {
        null
    }

    /** All actions: visible buttons, Wear OS actions and hidden "invisible" (car/auto) actions. */
    private fun allActions(n: Notification): List<Notification.Action> {
        val all = ArrayList<Notification.Action>()
        n.actions?.let { all.addAll(it) }
        try {
            all.addAll(Notification.WearableExtender(n).actions)
        } catch (e: Exception) {
        }
        all.addAll(invisibleActions(n))
        return all.filter { it.actionIntent != null }
    }

    /** NotificationCompat stores "invisible" actions (used by Android Auto) in the car extras bundle. */
    @Suppress("DEPRECATION")
    private fun invisibleActions(n: Notification): List<Notification.Action> {
        val out = ArrayList<Notification.Action>()
        try {
            val car = n.extras?.getBundle("android.car.EXTENSIONS") ?: return out
            val inv = car.getBundle("invisible_actions") ?: return out
            for (k in inv.keySet()) {
                val b = inv.getBundle(k) ?: continue
                val pi = b.getParcelable<PendingIntent>("actionIntent") ?: continue
                val title = b.getCharSequence("title") ?: ""
                val builder = Notification.Action.Builder(null as Icon?, title, pi)
                val ris = b.getParcelableArray("remoteInputs")
                if (ris != null) {
                    for (p: Parcelable in ris) {
                        val rb = p as? Bundle ?: continue
                        val key = rb.getString("resultKey") ?: continue
                        val ri = RemoteInput.Builder(key)
                            .setLabel(rb.getCharSequence("label"))
                            .setChoices(rb.getCharSequenceArray("choices"))
                            .setAllowFreeFormInput(rb.getBoolean("allowFreeFormInput", true))
                        rb.getBundle("extras")?.let { ri.addExtras(it) }
                        builder.addRemoteInput(ri.build())
                    }
                }
                builder.setSemanticAction(b.getInt("semanticAction", Notification.Action.SEMANTIC_ACTION_NONE))
                out.add(builder.build())
            }
        } catch (e: Exception) {
            // malformed extras: ignore
        }
        return out
    }

    private val MARK_READ_TITLE = Regex("(?i)(mark.*read|^read$|als gelesen|marcar como le)")

    /** Finds the app's "Mark as read" action (WhatsApp, Messenger, Telegram, Signal...). */
    fun findMarkReadAction(n: Notification): Notification.Action? {
        val all = allActions(n)
        return all.firstOrNull { it.semanticAction == Notification.Action.SEMANTIC_ACTION_MARK_AS_READ }
            ?: all.firstOrNull { a ->
                a.remoteInputs.isNullOrEmpty() && a.title?.toString()?.let { MARK_READ_TITLE.containsMatchIn(it.trim()) } == true
            }
    }

    /**
     * Every action that can take typed text, best first.
     *
     * Measured on a vivo V2503 / Android 17 (Reply Speed report): WhatsApp's phone Reply button
     * (a service) was confirmed in ~0.1 s, while Instagram's Wear OS reply (a broadcast) took 40-50 s
     * or never arrived: OriginOS holds broadcasts to a frozen app until it thaws. So: the phone
     * button first (what the notification shade presses), then car, then Wear; and within each,
     * services before broadcasts.
     */
    fun allReplyActions(n: Notification): List<Notification.Action> {
        fun ok(a: Notification.Action) = a.actionIntent != null && a.remoteInputs?.any { it.allowFreeFormInput } == true
        val wear = try { Notification.WearableExtender(n).actions.filter(::ok) } catch (e: Exception) { emptyList() }
        val car = invisibleActions(n).filter(::ok)
        val phone = (n.actions ?: emptyArray()).filter(::ok)
        val ranked = ArrayList<Pair<Int, Notification.Action>>()
        phone.forEach { ranked.add(0 + kindRank(it) to it) }
        car.forEach { ranked.add(10 + kindRank(it) to it) }
        wear.forEach { ranked.add(20 + kindRank(it) to it) }
        val out = ranked.sortedBy { it.first }.map { it.second }.distinctBy { it.actionIntent }
        for (a in out) sourceOf[a.actionIntent] = when { a in phone -> "phone"; a in car -> "car"; else -> "wear" }
        return out
    }

    /** Where each reply button came from (phone / car / wear), for the Reply Speed screen. */
    private val sourceOf = java.util.WeakHashMap<PendingIntent, String>()

    private fun kindRank(a: Notification.Action): Int {
        val pi = a.actionIntent ?: return 9
        if (Build.VERSION.SDK_INT < 31) return 0
        return when {
            pi.isForegroundService -> 0
            pi.isService -> 1
            pi.isBroadcast -> 2
            pi.isActivity -> 3
            else -> 4
        }
    }

    /** Short label of how a reply will travel, for the "Not confirmed" hint. */
    fun routeOf(a: Notification.Action): String {
        val pi = a.actionIntent ?: return "?"
        val src = sourceOf[pi]?.let { "$it-" } ?: ""
        if (Build.VERSION.SDK_INT < 31) return src + "reply"
        return src + when {
            pi.isBroadcast -> "broadcast"
            pi.isForegroundService -> "fg-service"
            pi.isService -> "service"
            pi.isActivity -> "activity"
            else -> "other"
        }
    }

    fun findReplyAction(n: Notification): Notification.Action? = allReplyActions(n).firstOrNull()
}
