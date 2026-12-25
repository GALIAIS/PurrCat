package com.galiais.agent.engine

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.TimeZone

// 只有会话归属完整时，首页才能跳过房间和轮次。
internal fun BotSpace.canDeferHistory(): Boolean =
    routines.none { it.enabled } && rounds.asReversed().none { it.active } &&
        rooms.all { room -> room.memberThreads.values.all { it.key in knownSessions } } &&
        rounds.all { round -> round.steps.all { it.key?.let(knownSessions::contains) != false } }

internal interface BotStore {
    // null 表示需要完整恢复，空集合表示已确认没有需要隐藏的会话。
    suspend fun idleSessions(env: String): Set<ConversationKey>? = null
    suspend fun load(env: String): BotSpace
    suspend fun recent(env: String): BotSpace = load(env)
    suspend fun older(space: BotSpace, room: String): BotSpace = load(space.env)
    suspend fun save(before: BotSpace, after: BotSpace)
}

private fun JSONObject.route(): RoleRouteConfig {
    val value = getJSONObject("route")
    return RoleRouteConfig.fromJson(value, value.getString("engineId"))
}

private fun JSONObject.ids(key: String): List<String> {
    val a = optJSONArray(key) ?: return emptyList()
    return List(a.length()) { a.getString(it) }
}

private fun <T : Enum<T>> enumOr(value: String?, fallback: T, values: List<T>): T =
    values.firstOrNull { it.name == value } ?: fallback

internal object BotCodec {
    private fun encodePolicy(p: BotProfilePolicy) = jsonOf(
        "ctx" to p.contextStrategy.name,
        "style" to p.outputStyle.name,
        "maxCost" to p.maxCostMicros,
        "timeout" to p.timeoutSec,
    )

    private fun decodePolicy(o: JSONObject?): BotProfilePolicy {
        if (o == null) return BotProfilePolicy()
        return BotProfilePolicy(
            contextStrategy = enumOr(o.str("ctx"), BotContextStrategy.PERSISTENT_THREAD, BotContextStrategy.entries),
            outputStyle = enumOr(o.str("style"), BotOutputStyle.FREE, BotOutputStyle.entries),
            maxCostMicros = if (o.isNull("maxCost") || !o.has("maxCost")) null else o.optLong("maxCost"),
            timeoutSec = o.optInt("timeout", 0),
        )
    }

    private fun encodeBoardItem(b: BotBoardItem) = jsonOf(
        "id" to b.id, "kind" to b.kind.name, "title" to b.title, "content" to b.content,
        "round" to b.sourceRoundId, "bot" to b.sourceBotId, "commit" to b.baseCommit,
        "pinned" to b.pinned, "resolved" to b.resolved, "at" to b.updatedAt,
    )

    private fun decodeBoardItem(o: JSONObject) = BotBoardItem(
        id = o.getString("id"),
        kind = enumOr(o.str("kind"), BotBoardKind.FACT, BotBoardKind.entries),
        title = o.getString("title"),
        content = o.getString("content"),
        sourceRoundId = o.str("round"),
        sourceBotId = o.str("bot"),
        baseCommit = o.str("commit"),
        pinned = o.optBoolean("pinned", false),
        resolved = o.optBoolean("resolved", false),
        updatedAt = o.optLong("at", 0L),
    )

    private fun encodeThread(t: BotThreadBinding) = jsonOf(
        "engine" to t.engineId, "session" to t.sessionId, "cwd" to t.cwd,
        "workspace" to t.workspace.name, "approval" to t.approval.name,
        "provider" to t.providerId, "model" to t.model, "seq" to t.lastSyncedSeq, "at" to t.updatedAt,
    )

    private fun decodeThread(o: JSONObject) = BotThreadBinding(
        engineId = o.getString("engine"),
        sessionId = o.getString("session"),
        cwd = o.getString("cwd"),
        providerId = o.optString("provider", ""),
        model = o.str("model"),
        lastSyncedSeq = o.optInt("seq", 0),
        workspace = enumOr(o.str("workspace"), BotWorkspacePolicy.READ_ONLY, BotWorkspacePolicy.entries),
        approval = enumOr(o.str("approval"), BotApproval.DEFAULT, BotApproval.entries),
        updatedAt = o.optLong("at", 0L),
    )

    private fun encodeAttachment(a: BotAttachment) = jsonOf("kind" to a.kind, "path" to a.path, "label" to a.label)

    private fun decodeAttachment(o: JSONObject) = BotAttachment(
        kind = o.optString("kind", "file"),
        path = o.getString("path"),
        label = o.optString("label", ""),
    )

    private fun encodeWorktree(w: BotWorktreeState) = jsonOf(
        "repoRoot" to w.repoRoot, "worktreePath" to w.worktreePath, "targetCwd" to w.targetCwd,
        "branch" to w.branch, "baseBranch" to w.baseBranch, "baseCommit" to w.baseCommit,
        "previewId" to w.previewId, "diff" to w.diffText, "files" to JSONArray(w.filesChanged),
        "added" to w.addedLines, "removed" to w.removedLines, "warning" to w.warning,
        "verification" to w.verification?.toJson(), "delivered" to w.deliveredCommit, "discarded" to w.discarded,
    )

    private fun decodeWorktree(o: JSONObject?): BotWorktreeState? {
        if (o == null) return null
        val root = o.str("repoRoot") ?: return null
        return BotWorktreeState(
            repoRoot = root,
            worktreePath = o.optString("worktreePath"),
            targetCwd = o.optString("targetCwd"),
            branch = o.optString("branch"),
            baseBranch = o.optString("baseBranch"),
            baseCommit = o.optString("baseCommit"),
            previewId = o.str("previewId"),
            diffText = o.optString("diff"),
            filesChanged = o.ids("files"),
            addedLines = o.optInt("added", 0),
            removedLines = o.optInt("removed", 0),
            warning = o.str("warning"),
            verification = o.obj("verification")?.let { TicketVerification.fromJson(it) },
            deliveredCommit = o.str("delivered"),
            discarded = o.optBoolean("discarded", false),
        )
    }

    private fun encodeTrace(t: BotStepTrace) = jsonOf(
        "read" to t.filesRead, "cmd" to t.commandsRun, "edit" to t.filesEdited,
        "add" to t.addedLines, "del" to t.removedLines, "dur" to t.durationMs,
        "cost" to t.costMicros, "req" to t.requests, "est" to t.estimated,
        "cmds" to JSONArray(t.commandHighlights), "paths" to JSONArray(t.editedPaths),
    )

    private fun decodeTrace(o: JSONObject?): BotStepTrace? {
        if (o == null) return null
        return BotStepTrace(
            filesRead = o.optInt("read", 0),
            commandsRun = o.optInt("cmd", 0),
            filesEdited = o.optInt("edit", 0),
            addedLines = o.optInt("add", 0),
            removedLines = o.optInt("del", 0),
            durationMs = o.optLong("dur", 0L),
            costMicros = if (o.isNull("cost") || !o.has("cost")) null else o.optLong("cost"),
            requests = o.optInt("req", 0),
            estimated = o.optBoolean("est", false),
            commandHighlights = o.ids("cmds"),
            editedPaths = o.ids("paths"),
        )
    }

    fun encode(value: Any): String = when (value) {
        is BotProfile -> jsonOf(
            "id" to value.id, "name" to value.name, "route" to value.route.toJson(),
            "instructions" to value.instructions, "private" to value.privateMemory, "avatar" to value.avatar.code,
            "policy" to encodePolicy(value.policy),
            "projMem" to JSONObject().apply { value.projectMemories.forEach { (k, v) -> put(k, v) } },
        )
        is BotRoom -> jsonOf(
            "id" to value.id, "title" to value.title, "cwd" to value.cwd, "members" to JSONArray(value.members),
            "notes" to value.notes, "mode" to value.mode.name, "edit" to value.canEdit,
            "policy" to value.effectivePolicy.name, "ctx" to value.contextStrategy.name,
            "board" to JSONArray(value.board.map(::encodeBoardItem)),
            "approvals" to JSONObject().apply { value.memberApprovals.forEach { (k, v) -> put(k, v.name) } },
            "threads" to JSONObject().apply { value.memberThreads.forEach { (k, v) -> put(k, encodeThread(v)) } },
            "joinSeq" to JSONObject().apply { value.memberJoinSeq.forEach { (k, v) -> put(k, v) } },
            "resetSeq" to value.topicResetSeq,
            "archived" to value.archived,
        )
        is BotRoutine -> jsonOf(
            "id" to value.id, "room" to value.room, "prompt" to value.prompt,
            "mode" to value.mode.name, "targets" to JSONArray(value.targets), "minutes" to value.minutes,
            "repeat" to value.repeat, "due" to value.due, "binding" to value.binding, "notice" to value.notice,
            "trigger" to value.triggerKind.name, "hour" to value.dailyHour, "minute" to value.dailyMinute,
            "tz" to value.timeZone, "charging" to value.charging, "unmetered" to value.unmetered,
            "skipUnchanged" to value.skipIfUnchanged, "lastCommit" to value.lastCommit,
            "maxCost" to value.maxDailyMicros,
        )
        is BotRound -> jsonOf(
            "id" to value.id, "room" to value.room, "prompt" to value.prompt,
            "mode" to value.mode.name, "created" to value.created, "quote" to value.quote, "routine" to value.routine,
            "seq" to value.seq, "policy" to value.workspacePolicy.name,
            "attachments" to JSONArray(value.attachments.map(::encodeAttachment)),
            "worktree" to value.worktree?.let(::encodeWorktree),
            "steps" to JSONArray(value.steps.map {
                jsonOf(
                    "bot" to it.bot, "name" to it.name, "route" to it.route.toJson(),
                    "phase" to it.phase.name, "session" to it.session, "text" to it.text,
                    "pass" to it.pass, "worktree" to it.worktree?.let(::encodeWorktree),
                    "trace" to it.trace?.let(::encodeTrace), "approval" to it.approval.name,
                )
            }),
        )
        else -> error("未知的 Bot 记录")
    }.toString()

    fun profile(o: JSONObject): BotProfile {
        val projObj = o.optJSONObject("projMem")
        val projMap = buildMap {
            if (projObj != null) {
                val keys = projObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    put(k, projObj.optString(k))
                }
            }
        }
        return BotProfile(
            id = o.getString("id"),
            name = o.getString("name"),
            route = o.route(),
            instructions = o.optString("instructions"),
            privateMemory = o.optString("private"),
            avatar = BotAvatar(o.opt("avatar") as? Int ?: -1),
            policy = decodePolicy(o.optJSONObject("policy")),
            projectMemories = projMap,
        )
    }

    fun room(o: JSONObject): BotRoom {
        val edit = o.optBoolean("edit", false)
        val policy = enumOr(
            o.str("policy"),
            if (edit && !o.has("policy")) BotWorkspacePolicy.DIRECT_WORKSPACE else BotWorkspacePolicy.READ_ONLY,
            BotWorkspacePolicy.entries,
        )
        val boardArr = o.optJSONArray("board")
        val board = if (boardArr == null) emptyList() else List(boardArr.length()) { decodeBoardItem(boardArr.getJSONObject(it)) }
        val threadsObj = o.optJSONObject("threads")
        val threads = buildMap {
            if (threadsObj != null) {
                val keys = threadsObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    threadsObj.optJSONObject(k)?.let { put(k, decodeThread(it)) }
                }
            }
        }
        val joinObj = o.optJSONObject("joinSeq")
        val joinMap = buildMap {
            if (joinObj != null) {
                val keys = joinObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    put(k, joinObj.optInt(k, 0))
                }
            }
        }
        return BotRoom(
            id = o.getString("id"),
            title = o.getString("title"),
            cwd = o.getString("cwd"),
            members = o.ids("members"),
            notes = o.optString("notes"),
            mode = enumOr(o.str("mode"), BotMode.PARALLEL, BotMode.entries),
            allowEdits = policy != BotWorkspacePolicy.READ_ONLY,
            workspacePolicy = policy,
            contextStrategy = enumOr(o.str("ctx"), BotContextStrategy.PERSISTENT_THREAD, BotContextStrategy.entries),
            board = board,
            memberThreads = threads,
            memberApprovals = buildMap {
                val permissions = o.optJSONObject("approvals") ?: return@buildMap
                for (id in o.ids("members")) {
                    val parsed = enumOr(permissions.str(id), BotApproval.DEFAULT, BotApproval.entries)
                    if (parsed != BotApproval.DEFAULT && (policy != BotWorkspacePolicy.READ_ONLY ||
                            parsed !in setOf(BotApproval.FULL_ACCESS, BotApproval.ACCEPT_EDITS, BotApproval.READ_ONLY))) put(id, parsed)
                }
            },
            memberJoinSeq = joinMap,
            topicResetSeq = o.optInt("resetSeq", 0),
            archived = o.optBoolean("archived", false),
        )
    }

    fun routine(o: JSONObject) = BotRoutine(
        id = o.getString("id"),
        room = o.getString("room"),
        prompt = o.getString("prompt"),
        mode = enumOr(o.str("mode"), BotMode.PARALLEL, BotMode.entries),
        targets = o.ids("targets"),
        minutes = o.optLong("minutes", 60L),
        repeat = o.optBoolean("repeat", false),
        due = if (o.isNull("due") || !o.has("due")) null else o.getLong("due"),
        binding = o.optString("binding"),
        notice = o.optString("notice"),
        triggerKind = enumOr(o.str("trigger"), BotTriggerKind.INTERVAL, BotTriggerKind.entries),
        dailyHour = o.optInt("hour", 9),
        dailyMinute = o.optInt("minute", 0),
        timeZone = o.str("tz") ?: TimeZone.getDefault().id,
        charging = o.optBoolean("charging", false),
        unmetered = o.optBoolean("unmetered", false),
        skipIfUnchanged = o.optBoolean("skipUnchanged", false),
        lastCommit = o.optString("lastCommit"),
        maxDailyMicros = if (o.isNull("maxCost") || !o.has("maxCost")) null else o.optLong("maxCost"),
    )

    fun round(o: JSONObject): BotRound {
        val steps = o.getJSONArray("steps")
        val attArr = o.optJSONArray("attachments")
        val attachments = if (attArr == null) emptyList() else List(attArr.length()) { decodeAttachment(attArr.getJSONObject(it)) }
        return BotRound(
            id = o.getString("id"),
            room = o.getString("room"),
            prompt = o.getString("prompt"),
            mode = enumOr(o.str("mode"), BotMode.PARALLEL, BotMode.entries),
            steps = List(steps.length()) { i ->
                val s = steps.getJSONObject(i)
                BotStep(
                    bot = s.getString("bot"),
                    name = s.getString("name"),
                    route = s.route(),
                    phase = enumOr(s.str("phase"), BotPhase.QUEUED, BotPhase.entries),
                    session = s.str("session"),
                    text = s.optString("text"),
                    pass = s.optInt("pass", 1),
                    worktree = decodeWorktree(s.optJSONObject("worktree")),
                    trace = decodeTrace(s.optJSONObject("trace")),
                    approval = enumOr(s.str("approval"), BotApproval.DEFAULT, BotApproval.entries),
                )
            },
            created = o.getLong("created"),
            quote = o.optString("quote"),
            routine = o.str("routine"),
            seq = o.optInt("seq", 0),
            workspacePolicy = enumOr(o.str("policy"), BotWorkspacePolicy.READ_ONLY, BotWorkspacePolicy.entries),
            attachments = attachments,
            worktree = decodeWorktree(o.optJSONObject("worktree")),
        )
    }
}

internal class BotDatabase(context: Context) : SQLiteOpenHelper(context, "bot-rooms.db", null, 2), BotStore {
    private val databaseFile = context.getDatabasePath("bot-rooms.db")

    override fun onOpen(db: SQLiteDatabase) {
        if (db.isReadOnly) return
        db.execSQL("CREATE TABLE IF NOT EXISTS bot_idle_env(env TEXT PRIMARY KEY NOT NULL)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_bot_history ON bot_rounds(env,room_id)")
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS bot_profiles(env TEXT NOT NULL, id TEXT NOT NULL, body TEXT NOT NULL, PRIMARY KEY(env,id))")
        db.execSQL("CREATE TABLE IF NOT EXISTS bot_rooms(env TEXT NOT NULL, id TEXT NOT NULL, body TEXT NOT NULL, PRIMARY KEY(env,id))")
        db.execSQL("CREATE TABLE IF NOT EXISTS bot_rounds(env TEXT NOT NULL, id TEXT NOT NULL, room_id TEXT NOT NULL, seq INTEGER NOT NULL, created_at INTEGER NOT NULL, body TEXT NOT NULL, PRIMARY KEY(env,id))")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_bot_rounds_room ON bot_rounds(env, room_id, seq, created_at)")
        db.execSQL("CREATE TABLE IF NOT EXISTS bot_routines(env TEXT NOT NULL, id TEXT NOT NULL, room_id TEXT NOT NULL, body TEXT NOT NULL, PRIMARY KEY(env,id))")
        db.execSQL("CREATE TABLE IF NOT EXISTS bot_known_sessions(env TEXT NOT NULL, engine TEXT NOT NULL, session_id TEXT NOT NULL, PRIMARY KEY(env,engine,session_id))")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = onCreate(db)

    private fun knownSessions(db: SQLiteDatabase, env: String): Set<ConversationKey> =
        db.rawQuery("SELECT engine, session_id FROM bot_known_sessions WHERE env=?", arrayOf(env)).use { rows ->
            buildSet {
                while (rows.moveToNext()) add(ConversationKey(EngineKind.of(rows.getString(0)), rows.getString(1)))
            }
        }

    override suspend fun idleSessions(env: String): Set<ConversationKey>? = withContext(Dispatchers.IO) {
        if (!databaseFile.exists()) return@withContext emptySet()
        val db = readableDatabase
        if (db.isReadOnly) return@withContext null
        // 标记和归属在同一读快照中，LEFT JOIN 保留无会话的空闲环境。
        db.rawQuery("SELECT k.engine,k.session_id FROM bot_idle_env i LEFT JOIN bot_known_sessions k " +
            "ON k.env=i.env WHERE i.env=?", arrayOf(env)).use { rows ->
            if (!rows.moveToFirst()) return@withContext null
            buildSet {
                do {
                    if (!rows.isNull(0)) add(ConversationKey(EngineKind.of(rows.getString(0)), rows.getString(1)))
                } while (rows.moveToNext())
            }
        }
    }

    override suspend fun load(env: String) = read(env, recent = false)
    override suspend fun recent(env: String) = read(env, recent = idleSessions(env) != null)

    // Preserve insertion order, including retries and rounds sharing a timestamp or sequence number.
    private fun page(db: SQLiteDatabase, env: String, room: String, before: String? = null): List<BotRound> {
        val anchor = if (before == null) "" else " AND rowid < (SELECT rowid FROM bot_rounds WHERE env=? AND room_id=? AND id=?)"
        val args = if (before == null) arrayOf(env, room) else arrayOf(env, room, env, room, before)
        return db.rawQuery("SELECT body FROM bot_rounds WHERE env=? AND room_id=?$anchor ORDER BY rowid DESC LIMIT 31", args).use { rows ->
            buildList { while (rows.moveToNext()) add(BotCodec.round(JSONObject(rows.getString(0)))) }
        }
    }

    override suspend fun older(space: BotSpace, room: String) = withContext(Dispatchers.IO) {
        val first = space.rounds.first { it.room == room }
        val previous = page(readableDatabase, space.env, room, first.id)
        check(previous.isNotEmpty()) { "房间历史已变化，请重新打开" }
        space.copy(
            rounds = previous.take(30).asReversed() + space.rounds,
            earlierRooms = if (previous.size > 30) space.earlierRooms else space.earlierRooms - room,
        )
    }

    private suspend fun read(env: String, recent: Boolean): BotSpace = withContext(Dispatchers.IO) {
        val db = readableDatabase
        fun <T> readTable(table: String, decode: (JSONObject) -> T): List<T> = db.rawQuery(
            "SELECT body FROM $table WHERE env=? ORDER BY rowid", arrayOf(env),
        ).use { rows -> buildList { while (rows.moveToNext()) add(decode(JSONObject(rows.getString(0)))) } }

        val rooms = readTable("bot_rooms", BotCodec::room)
        val earlier = mutableSetOf<String>()
        val rounds = if (!recent) readTable("bot_rounds", BotCodec::round) else rooms.flatMap { room ->
            val page = page(db, env, room.id)
            if (page.size > 30) earlier.add(room.id)
            page.take(30).asReversed()
        }
        BotSpace(env, readTable("bot_profiles", BotCodec::profile), rooms, rounds,
            readTable("bot_routines", BotCodec::routine), knownSessions(db, env), earlier)
    }

    override suspend fun save(before: BotSpace, after: BotSpace) = withContext(Dispatchers.IO) {
        require(before.env == after.env)
        require(before.earlierRooms.isEmpty() && after.earlierRooms.isEmpty()) { "不能保存不完整的房间历史" }
        val db = writableDatabase
        fun upsert(table: String, id: String, values: ContentValues, existed: Boolean) {
            if (!existed || db.update(table, values, "env=? AND id=?", arrayOf(after.env, id)) == 0) {
                values.put("env", after.env)
                values.put("id", id)
                db.insertOrThrow(table, null, values)
            }
        }
        db.beginTransaction()
        try {
            fun <T : Any> diffSimple(table: String, old: List<T>, new: List<T>, id: (T) -> String) {
                if (old === new) return
                val removed = old.associateBy(id).toMutableMap()
                for (item in new) {
                    val key = id(item)
                    val prior = removed.remove(key)
                    if (item == prior) continue
                    val cv = ContentValues().apply { put("body", BotCodec.encode(item)) }
                    upsert(table, key, cv, prior != null)
                }
                for (key in removed.keys) db.delete(table, "env=? AND id=?", arrayOf(after.env, key))
            }
            diffSimple("bot_profiles", before.profiles, after.profiles, BotProfile::id)
            diffSimple("bot_rooms", before.rooms, after.rooms, BotRoom::id)
            if (before.rounds !== after.rounds) {
                val removed = before.rounds.associateBy(BotRound::id).toMutableMap()
                for (item in after.rounds) {
                    val prior = removed.remove(item.id)
                    if (item == prior) continue
                    val cv = ContentValues().apply {
                        put("room_id", item.room)
                        put("seq", item.seq)
                        put("created_at", item.created)
                        put("body", BotCodec.encode(item))
                    }
                    upsert("bot_rounds", item.id, cv, prior != null)
                }
                for (key in removed.keys) db.delete("bot_rounds", "env=? AND id=?", arrayOf(after.env, key))
            }
            if (before.routines !== after.routines) {
                val removed = before.routines.associateBy(BotRoutine::id).toMutableMap()
                for (item in after.routines) {
                    val prior = removed.remove(item.id)
                    if (item == prior) continue
                    val cv = ContentValues().apply {
                        put("room_id", item.room)
                        put("body", BotCodec.encode(item))
                    }
                    upsert("bot_routines", item.id, cv, prior != null)
                }
                for (key in removed.keys) db.delete("bot_routines", "env=? AND id=?", arrayOf(after.env, key))
            }
            if (before.knownSessions != after.knownSessions) {
                for (key in after.knownSessions - before.knownSessions) {
                    db.execSQL("INSERT OR IGNORE INTO bot_known_sessions(env,engine,session_id) VALUES(?,?,?)",
                        arrayOf(after.env, key.engine.id, key.id))
                }
                for (key in before.knownSessions - after.knownSessions) {
                    db.delete("bot_known_sessions", "env=? AND engine=? AND session_id=?",
                        arrayOf(after.env, key.engine.id, key.id))
                }
            }
            if (after.canDeferHistory()) {
                db.execSQL("INSERT OR IGNORE INTO bot_idle_env(env) VALUES(?)", arrayOf(after.env))
            } else {
                db.delete("bot_idle_env", "env=?", arrayOf(after.env))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }
}
