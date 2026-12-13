package com.galiais.agent.engine

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal data class OperationRecord(val id: String, val role: String, val started: Long, val status: String,
    val costMicros: Long?, val estimated: Boolean, val session: String, val engine: String)
internal data class RunRecord(val at: Long, val source: String, val message: String, val head: String, val version: Long)

/** App-private, single writer. Never stores request bodies, credentials or model reasoning in the operation journal. */
internal class SuperAgentStore(context: Context) : SQLiteOpenHelper(context, "super-agent.db", null, 2) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE tickets(env TEXT,id TEXT,rev INTEGER,stage TEXT,body TEXT,PRIMARY KEY(env,id))")
        db.execSQL("CREATE TABLE goals(env TEXT,id TEXT,rev INTEGER,body TEXT,PRIMARY KEY(env,id))")
        db.execSQL("""CREATE TABLE runs(env TEXT,goal TEXT,run TEXT,version INTEGER,created INTEGER,
            source TEXT,head TEXT,message TEXT,PRIMARY KEY(env,goal,run))""")
        db.execSQL("""CREATE TABLE operations(env TEXT,id TEXT,goal TEXT,role TEXT,started INTEGER,engine TEXT,
            session TEXT,scope TEXT,status TEXT,cost INTEGER,estimated INTEGER,requests INTEGER,PRIMARY KEY(env,id))""")
        db.execSQL("CREATE INDEX budget ON operations(env,goal,started)")
        db.execSQL("CREATE INDEX journal ON runs(env,goal,created)")
        addProjectLimits(db)
    }
    private fun addProjectLimits(db: SQLiteDatabase) {
        db.execSQL("ALTER TABLE operations ADD COLUMN project TEXT")
        db.execSQL("CREATE INDEX projectUsage ON operations(env,project,started)")
        db.execSQL("CREATE TABLE limits(env TEXT,project TEXT,calls INTEGER,micros INTEGER,zone TEXT,PRIMARY KEY(env,project))")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        check(oldVersion == 1 && newVersion == 2)
        addProjectLimits(db)
    }

    private suspend fun <T> transaction(block: SQLiteDatabase.() -> T): T = withContext(Dispatchers.IO) {
        val db = writableDatabase
        db.beginTransaction()
        try { db.block().also { db.setTransactionSuccessful() } } finally { db.endTransaction() }
    }

    private fun SQLiteDatabase.number(sql: String, vararg args: String): Long =
        rawQuery(sql, arrayOf(*args)).use { if (it.moveToFirst()) it.getLong(0) else -1L }

    suspend fun listTickets(env: String, legacy: JSONObject): JSONObject = transaction {
        var invalid = legacy.optInt("invalid")
        val items = JSONArray()
        for (item in legacy.arr("tickets").objects()) {
            val id = item.cleanStr("id")
            val deleted = item.optBoolean("deleted")
            val stage = if (deleted) "deleted" else item.optString("stage")
            if (id == null || !id.matches(Regex("[a-zA-Z0-9_-]{1,96}")) ||
                !deleted && (TicketStage.entries.none { it.id == stage } || item.cleanStr("repoCwd") == null ||
                    runCatching { WorkTicket.fromJson(item) }.isFailure)) {
                invalid++
                continue
            }
            // A legacy record can never convey permission to invoke a maintenance worker.
            item.remove("repair")
            execSQL("INSERT OR IGNORE INTO tickets VALUES(?,?,?,?,?)",
                arrayOf<Any?>(env, id, item.optLong("revision"), stage, if (deleted) null else item.toString()))
        }
        rawQuery("SELECT body FROM tickets WHERE env=? AND stage!='deleted'", arrayOf(env)).use {
            while (it.moveToNext()) {
                val record = runCatching { JSONObject(it.getString(0)).also(WorkTicket::fromJson) }.getOrNull()
                if (record == null) invalid++ else items.put(record)
            }
        }
        jsonOf("tickets" to items, "invalid" to invalid)
    }

    suspend fun saveTicket(env: String, ticket: JSONObject, expected: Long): JSONObject = transaction {
        val id = ticket.getString("id")
        val revision = ticket.getLong("revision")
        val stage = ticket.getString("stage")
        val text = ticket.toString()
        rawQuery("SELECT rev,stage,body FROM tickets WHERE env=? AND id=?", arrayOf(env, id)).use { row ->
            if (row.moveToFirst()) {
                if (row.getLong(0) == revision && text == row.getString(2)) return@transaction jsonOf("ok" to true, "revision" to revision)
                check(row.getLong(0) == expected && row.getString(1) != "deleted") { "工单修订冲突" }
                check(row.getString(1) !in setOf("merged", "discarded") || row.getString(1) == stage) { "工单已结束" }
            } else check(expected == 0L) { "缺少原工单" }
        }
        check(revision > expected) { "工单修订冲突" }
        execSQL("INSERT OR REPLACE INTO tickets VALUES(?,?,?,?,?)", arrayOf(env, id, revision, stage, text))
        jsonOf("ok" to true, "revision" to revision)
    }

    suspend fun deleteTicket(env: String, id: String, revision: Long): JSONObject = transaction {
        check(number("SELECT rev FROM tickets WHERE env=? AND id=?", env, id) == revision) { "工单已变化，请刷新" }
        execSQL("UPDATE tickets SET rev=rev+1,stage='deleted',body=NULL WHERE env=? AND id=?", arrayOf(env, id))
        jsonOf("ok" to true)
    }

    suspend fun goals(env: String): List<MaintenanceState> = transaction {
        buildList {
            rawQuery("SELECT body FROM goals WHERE env=? AND body IS NOT NULL ORDER BY rowid DESC", arrayOf(env)).use {
                while (it.moveToNext()) add(MaintenanceState.parse(JSONObject(it.getString(0))))
            }
        }
    }

    private fun SQLiteDatabase.goal(env: String, id: String): MaintenanceState? =
        rawQuery("SELECT body FROM goals WHERE env=? AND id=?", arrayOf(env, id)).use {
            if (it.moveToFirst() && !it.isNull(0)) MaintenanceState.parse(JSONObject(it.getString(0))) else null
        }

    private fun SQLiteDatabase.writeGoal(env: String, state: MaintenanceState) {
        val id = state.plan.id
        val rev = number("SELECT rev FROM goals WHERE env=? AND id=?", env, id)
        check(rev.coerceAtLeast(0) == state.revision - 1) { "计划已变化，请刷新" }
        execSQL("INSERT OR REPLACE INTO goals VALUES(?,?,?,?)", arrayOf<Any?>(env, id, state.revision, state.toJson().toString()))
    }

    suspend fun put(env: String, state: MaintenanceState) = transaction { writeGoal(env, state) }

    suspend fun erase(env: String, state: MaintenanceState) = transaction {
        val id = state.plan.id
        check(goal(env, id)?.revision == state.revision && !state.enabled) { "请先暂停计划" }
        execSQL("UPDATE goals SET rev=rev+1,body=NULL WHERE env=? AND id=?", arrayOf(env, id))
        execSQL("DELETE FROM runs WHERE env=? AND goal=?", arrayOf(env, id))
        // Retain anonymous charges so deleting a plan cannot restore today's project budget.
        execSQL("UPDATE operations SET goal='',session='',scope='' WHERE env=? AND goal=? AND status NOT IN ('sent','unknown')",
            arrayOf(env, id))
    }

    suspend fun claim(env: String, state: MaintenanceState, key: String, now: Long, source: String): Boolean = transaction {
        val plan = state.plan
        val current = goal(env, plan.id) ?: return@transaction false
        if (current.revision != state.revision || !current.active(now)) return@transaction false
        if (number("SELECT COUNT(*) FROM runs WHERE env=? AND goal=? AND (run=? OR message IS NULL)", env, plan.id, key) != 0L)
            return@transaction false
        execSQL("INSERT INTO runs VALUES(?,?,?,?,?,?,NULL,NULL)", arrayOf<Any?>(env, plan.id, key, plan.version, now, source))
        true
    }

    suspend fun finish(env: String, state: MaintenanceState, key: String) = transaction {
        val id = state.plan.id
        check(number("SELECT version FROM runs WHERE env=? AND goal=? AND run=? AND message IS NULL",
            env, id, key) == state.plan.version) { "巡检回执已过期" }
        writeGoal(env, state)
        execSQL("UPDATE runs SET head=?, message=? WHERE env=? AND goal=? AND run=?",
            arrayOf(state.lastHead, state.status, env, id, key))
        execSQL("""DELETE FROM runs WHERE env=? AND goal=? AND rowid NOT IN
            (SELECT rowid FROM runs WHERE env=? AND goal=? ORDER BY created DESC,rowid DESC LIMIT 90)""",
            arrayOf(env, id, env, id))
    }

    suspend fun interrupt(env: String, id: String, key: String) = transaction {
        execSQL("UPDATE runs SET message='巡检中断' WHERE env=? AND goal=? AND run=? AND message IS NULL", arrayOf(env, id, key))
    }

    suspend fun recover(env: String) = transaction {
        execSQL("UPDATE runs SET message='上次巡检中断' WHERE env=? AND message IS NULL", arrayOf(env))
        execSQL("UPDATE operations SET status='unknown' WHERE env=? AND status='sent'", arrayOf(env))
    }

    suspend fun history(env: String, id: String): List<RunRecord> = transaction {
        buildList {
            rawQuery("""SELECT created,source,message,head,version FROM runs
                WHERE env=? AND goal=? ORDER BY created DESC,rowid DESC LIMIT 90""", arrayOf(env, id)).use {
                while (it.moveToNext()) add(RunRecord(it.getLong(0), it.getString(1), it.getString(2) ?: "正在检查",
                    it.getString(3).orEmpty(), it.getLong(4)))
            }
        }
    }

    private fun SQLiteDatabase.budget(env: String, project: String): ProjectBudget {
        rawQuery("SELECT calls,micros,zone FROM limits WHERE env=? AND project=?", arrayOf(env, project)).use {
            return if (!it.moveToFirst()) ProjectBudget() else ProjectBudget(if (it.isNull(0)) null else it.getInt(0),
                if (it.isNull(1)) null else it.getLong(1), it.getString(2))
        }
    }

    suspend fun setLimit(env: String, project: String, policy: ProjectBudget) = transaction {
        policy.validate()
        execSQL("INSERT OR REPLACE INTO limits VALUES(?,?,?,?,?)",
            arrayOf<Any?>(env, project, policy.calls, policy.micros, policy.zone))
    }

    suspend fun spending(env: String, project: String): ProjectSpending = transaction {
        val policy = budget(env, project)
        rawQuery("""SELECT COUNT(*),COALESCE(SUM(cost),0),COUNT(*)-COUNT(cost) FROM operations
            WHERE env=? AND project=? AND started>=? AND status!='notSent'""",
            arrayOf(env, project, policy.midnight(System.currentTimeMillis()).toString())).use {
            it.moveToFirst()
            ProjectSpending(policy, it.getInt(0), it.getLong(1), it.getInt(2))
        }
    }

    suspend fun reserve(env: String, id: String, role: String, child: ConversationKey, scope: String,
        grant: RepairAuthorization?, now: Long, project: String = scope) = transaction {
        val goalId = grant?.goal.orEmpty()
        val policy = budget(env, project)
        val count = number("SELECT COUNT(*) FROM operations WHERE env=? AND project=? AND started>=? AND status!='notSent'",
            env, project, policy.midnight(now).toString())
        policy.checkNext(count)
        check(number("""SELECT COUNT(*) FROM operations WHERE env=? AND
            ((engine=? AND session=?) OR scope=? OR scope LIKE ? || '/%' OR ? LIKE scope || '/%')
            AND status IN ('sent','unknown')""",
            env, child.engine.id, child.id, scope, scope, scope) == 0L) { "目录正在使用或上次执行待核对" }
        if (grant != null) {
            val current = checkNotNull(goal(env, goalId)) { "维护授权已撤销" }
            val plan = current.plan
            check(plan.version == grant.version && current.active(now) && now < grant.deadline &&
                current.lastRepairInput == grant.input && plan.file == grant.file) { "维护授权已失效" }
            val used = number("SELECT COUNT(*) FROM operations WHERE env=? AND goal=? AND started>=? AND status!='notSent'",
                env, goalId, plan.midnight(now).toString())
            val outstanding = number("SELECT COUNT(*) FROM operations WHERE env=? AND goal=? AND (status IN ('sent','unknown') OR cost IS NULL)", env, goalId)
            check(canReserveRepair(plan, used.toInt(), outstanding.toInt(), now)) { "修复额度不足或有待核算费用" }
        }
        execSQL("INSERT INTO operations VALUES(?,?,?,?,?,?,?,?,'sent',NULL,1,0,?)",
            arrayOf<Any?>(env, id, goalId, role, now, child.engine.id, child.id, scope, project))
    }

    suspend fun settle(env: String, id: String, status: String, usage: UsageSettlement?) = transaction {
        execSQL("""UPDATE operations SET status=?,cost=?,estimated=?,requests=?
            WHERE env=? AND id=? AND status IN ('sent','unknown')""",
            arrayOf<Any?>(status, usage?.micros, if (usage?.estimated != false) 1 else 0, usage?.requests ?: 0, env, id))
        execSQL("""DELETE FROM operations WHERE env=? AND started<? AND status NOT IN ('sent','unknown') AND cost IS NOT NULL""",
            arrayOf<Any?>(env, System.currentTimeMillis() - 90 * DAY))
    }

    suspend fun journal(env: String): List<OperationRecord> = transaction {
        buildList {
            rawQuery("""SELECT id,role,started,status,cost,estimated,session,engine FROM operations WHERE env=?
                ORDER BY status IN ('sent','unknown') DESC,started DESC LIMIT 100""", arrayOf(env)).use {
                while (it.moveToNext()) add(OperationRecord(it.getString(0), it.getString(1), it.getLong(2), it.getString(3),
                    if (it.isNull(4)) null else it.getLong(4), it.getInt(5) == 1, it.getString(6), it.getString(7)))
            }
        }
    }
}
