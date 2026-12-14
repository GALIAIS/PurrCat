package com.galiais.agent.engine

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal interface BotStore {
    suspend fun load(env: String): BotSpace
    suspend fun save(before: BotSpace, after: BotSpace)
}

private fun JSONObject.route(): RoleRouteConfig {
    val value = getJSONObject("route")
    return RoleRouteConfig.fromJson(value, value.getString("engineId"))
}

private fun JSONObject.ids(key: String): List<String> {
    val a = getJSONArray(key)
    return List(a.length()) { a.getString(it) }
}

internal object BotCodec {
    fun encode(value: Any): String = when (value) {
        is BotProfile -> jsonOf("id" to value.id, "name" to value.name, "route" to value.route.toJson(),
            "instructions" to value.instructions, "private" to value.privateMemory, "avatar" to value.avatar.code)
        is BotRoom -> jsonOf("id" to value.id, "title" to value.title, "cwd" to value.cwd, "members" to JSONArray(value.members),
            "notes" to value.notes, "mode" to value.mode.name, "edit" to value.allowEdits)
        is BotRoutine -> jsonOf("id" to value.id, "room" to value.room, "prompt" to value.prompt,
            "mode" to value.mode.name, "targets" to JSONArray(value.targets), "minutes" to value.minutes,
            "repeat" to value.repeat, "due" to value.due, "binding" to value.binding, "notice" to value.notice)
        is BotRound -> jsonOf("id" to value.id, "room" to value.room, "prompt" to value.prompt,
            "mode" to value.mode.name, "created" to value.created, "quote" to value.quote, "routine" to value.routine,
            "steps" to JSONArray(value.steps.map {
                jsonOf("bot" to it.bot, "name" to it.name, "route" to it.route.toJson(),
                    "phase" to it.phase.name, "session" to it.session, "text" to it.text)
            }))
        else -> error("未知的 Bot 记录")
    }.toString()

    fun profile(o: JSONObject) = BotProfile(o.getString("id"), o.getString("name"), o.route(),
        o.getString("instructions"), o.getString("private"), BotAvatar(o.opt("avatar") as? Int ?: -1))
    fun room(o: JSONObject) = BotRoom(o.getString("id"), o.getString("title"), o.getString("cwd"),
        o.ids("members"), o.getString("notes"), BotMode.valueOf(o.getString("mode")), o.getBoolean("edit"))
    fun routine(o: JSONObject) = BotRoutine(o.getString("id"), o.getString("room"), o.getString("prompt"),
        BotMode.valueOf(o.getString("mode")), o.ids("targets"), o.getLong("minutes"), o.getBoolean("repeat"),
        if (o.isNull("due")) null else o.getLong("due"), o.getString("binding"), o.getString("notice"))
    fun round(o: JSONObject): BotRound {
        val steps = o.getJSONArray("steps")
        return BotRound(o.getString("id"), o.getString("room"), o.getString("prompt"),
            BotMode.valueOf(o.getString("mode")), List(steps.length()) { i ->
                val s = steps.getJSONObject(i)
                BotStep(s.getString("bot"), s.getString("name"), s.route(), BotPhase.valueOf(s.getString("phase")),
                    s.str("session"), s.getString("text"))
            }, o.getLong("created"), o.getString("quote"), o.str("routine"))
    }
}

/** Commit the next wake time and its round together. Keep the original row order on updates. */
internal class BotDatabase(context: Context) : SQLiteOpenHelper(context, "bot-rooms.db", null, 1), BotStore {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE records(env TEXT, kind TEXT, id TEXT, body TEXT NOT NULL, PRIMARY KEY(env,kind,id))")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = error("未知的 Bot 数据版本")

    override suspend fun load(env: String): BotSpace = withContext(Dispatchers.IO) {
        fun <T> read(kind: String, decode: (JSONObject) -> T) = readableDatabase.rawQuery(
            "SELECT body FROM records WHERE env=? AND kind=? ORDER BY rowid", arrayOf(env, kind)
        ).use { rows -> buildList { while (rows.moveToNext()) add(decode(JSONObject(rows.getString(0)))) } }
        BotSpace(env, read("bot", BotCodec::profile), read("room", BotCodec::room),
            read("round", BotCodec::round), read("routine", BotCodec::routine))
    }

    override suspend fun save(before: BotSpace, after: BotSpace) = withContext(Dispatchers.IO) {
        require(before.env == after.env)
        val db = writableDatabase
        fun <T : Any> diff(kind: String, old: List<T>, new: List<T>, id: (T) -> String) {
            if (old === new) return
            val removed = old.associateBy(id).toMutableMap()
            for (item in new) {
                val key = id(item)
                val prior = removed.remove(key)
                if (item == prior) continue
                val args = arrayOf(BotCodec.encode(item), after.env, kind, key)
                if (prior == null) db.execSQL("INSERT INTO records(body,env,kind,id) VALUES(?,?,?,?)", args)
                else db.execSQL("UPDATE records SET body=? WHERE env=? AND kind=? AND id=?", args)
            }
            for (key in removed.keys) db.delete("records", "env=? AND kind=? AND id=?", arrayOf(after.env, kind, key))
        }
        db.beginTransaction()
        try {
            diff("bot", before.profiles, after.profiles, BotProfile::id)
            diff("room", before.rooms, after.rooms, BotRoom::id)
            diff("round", before.rounds, after.rounds, BotRound::id)
            diff("routine", before.routines, after.routines, BotRoutine::id)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }
}
