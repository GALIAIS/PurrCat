package com.galiais.agent

import com.galiais.agent.engine.LessonItem
import com.galiais.agent.engine.MemoryDecayBand
import com.galiais.agent.engine.MemoryDreamProposal
import com.galiais.agent.engine.PendingSkillCandidate
import com.galiais.agent.engine.SkillVersionSnapshot
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryAndCrystallizeModelTest {

    @Test
    fun `MemoryDecayBand maps wire values and daysUntil boundaries accurately`() {
        assertEquals(MemoryDecayBand.STRONG, MemoryDecayBand.fromWire("strong"))
        assertEquals(MemoryDecayBand.FADING, MemoryDecayBand.fromWire("FADING"))
        assertEquals(MemoryDecayBand.FADED, MemoryDecayBand.fromWire("faded"))
        assertEquals(MemoryDecayBand.STRONG, MemoryDecayBand.fromWire(null))
        assertEquals(MemoryDecayBand.STRONG, MemoryDecayBand.fromWire("unknown"))

        assertEquals(MemoryDecayBand.STRONG, MemoryDecayBand.fromDaysUntil(null))
        assertEquals(MemoryDecayBand.FADED, MemoryDecayBand.fromDaysUntil(0.0))
        assertEquals(MemoryDecayBand.FADED, MemoryDecayBand.fromDaysUntil(-2.0))
        assertEquals(MemoryDecayBand.FADED, MemoryDecayBand.fromDaysUntil(Double.NaN))
        assertEquals(MemoryDecayBand.FADING, MemoryDecayBand.fromDaysUntil(0.5))
        assertEquals(MemoryDecayBand.FADING, MemoryDecayBand.fromDaysUntil(7.0))
        assertEquals(MemoryDecayBand.STRONG, MemoryDecayBand.fromDaysUntil(7.1))
    }

    @Test
    fun `PendingSkillCandidate parses node snake_case payload and round-trips cleanly`() {
        val raw = JSONObject()
            .put("slug", "deploy-checklist")
            .put("name", "Deploy Checklist")
            .put("description", "Verify tests before deploy")
            .put("triggers", JSONArray(listOf("deploy", "发布检查")))
            .put("source", "memory_dream")
            .put("kind", "update")
            .put("target", "deploy-checklist")
            .put("base_version", 3)
            .put("content_sha256", "a".repeat(64))
            .put("has_scripts", true)
            .put("scripts", JSONArray(listOf("check.mjs")))
            .put("staged_at", 1735000000000L)
            .put("content", "---\nname: Deploy Checklist\n---\nRun checks")

        val parsed = PendingSkillCandidate.fromJson(raw)
        assertEquals("deploy-checklist", parsed.slug)
        assertTrue(parsed.isUpdate)
        assertEquals(3, parsed.baseVersion)
        assertEquals("a".repeat(64), parsed.contentSha256)
        assertTrue(parsed.hasScripts)
        assertEquals(listOf("check.mjs"), parsed.scripts)
        assertEquals(listOf("deploy", "发布检查"), parsed.triggers)
        assertNull(parsed.integrityError)

        val roundTrip = PendingSkillCandidate.fromJson(parsed.toJson())
        assertEquals(parsed, roundTrip)

        val list = PendingSkillCandidate.fromJsonList(JSONArray().put(raw).put(JSONObject().put("name", "missing-slug")))
        assertEquals(1, list.size)
        assertEquals("deploy-checklist", list[0].slug)
    }

    @Test
    fun `SkillVersionSnapshot parses snapshots and skips invalid versions in list`() {
        val snap = SkillVersionSnapshot(
            version = 4,
            filename = "v4-SKILL.md",
            path = "/home/agent/.galiais/extensions/skills/demo/.versions/v4-SKILL.md",
            sizeBytes = 1024L,
            mtimeMs = 1735000100000L,
            sha256 = "b".repeat(64),
        )
        val roundTrip = SkillVersionSnapshot.fromJson(snap.toJson())
        assertEquals(snap, roundTrip)

        val snake = JSONObject()
            .put("version", 2)
            .put("size_bytes", 512L)
            .put("mtime_ms", 1735000000000L)
            .put("sha256", "c".repeat(64))
        val parsedSnake = SkillVersionSnapshot.fromJson(snake)
        assertEquals("v2-SKILL.md", parsedSnake.filename)
        assertEquals(512L, parsedSnake.sizeBytes)

        val arr = JSONArray().put(snake).put(JSONObject().put("version", 0))
        val list = SkillVersionSnapshot.fromJsonList(arr)
        assertEquals(1, list.size)
        assertEquals(2, list[0].version)
    }

    @Test
    fun `LessonItem derives decayBand, clamps importance, and preserves standing rule flags`() {
        val raw = JSONObject()
            .put("id", "les_01")
            .put("rule", "Always run node unit tests before reporting")
            .put("negative", "Never skip failing tests")
            .put("kind", "rule")
            .put("scope", "PurrCat/runtime")
            .put("applies", "always")
            .put("source", "user_explicit")
            .put("importance", 1.8)
            .put("tags", JSONArray(listOf("testing", "safety")))
            .put("createdAt", 1735000000000L)
            .put("updatedAt", 1735000050000L)
            .put("daysToFade", 4.5)

        val item = LessonItem.fromJson(raw)
        assertTrue(item.isStandingRule)
        assertTrue(item.isUserExplicit)
        assertEquals(1.0, item.importance, 1e-9)
        assertEquals(MemoryDecayBand.FADING, item.decayBand)
        assertEquals(4.5, item.daysToFade!!, 1e-9)

        val roundTrip = LessonItem.fromJson(item.toJson())
        assertEquals(item, roundTrip)

        val permanent = LessonItem.fromJson(
            JSONObject()
                .put("id", "les_02")
                .put("rule", "Keep credentials out of logs")
                .put("daysToFade", JSONObject.NULL),
        )
        assertFalse(permanent.isStandingRule)
        assertFalse(permanent.isUserExplicit)
        assertNull(permanent.daysToFade)
        assertEquals(MemoryDecayBand.STRONG, permanent.decayBand)
    }

    @Test
    fun `MemoryDreamProposal parses camelCase and snake_case payloads and skips malformed rows`() {
        val raw = JSONObject()
            .put("id", "drm_near_duplicate_abc123")
            .put("kind", "near_duplicate")
            .put("status", "pending")
            .put("scope", "global")
            .put("summary", "Deduplicate 1 near-duplicate lesson")
            .put("source_ids", JSONArray(listOf("les_1", "les_2")))
            .put("target_ids", JSONArray(listOf("les_2")))
            .put("leader_id", "les_1")
            .put("merged_text", "Always run unit tests")
            .put("reason", "lexical similarity >= 0.85")
            .put("created_at", 1735000000000L)
            .put("resolved_at", JSONObject.NULL)

        val prop = MemoryDreamProposal.fromJson(raw)
        assertTrue(prop.isPending)
        assertEquals(listOf("les_1", "les_2"), prop.sourceIds)
        assertEquals(listOf("les_2"), prop.targetIds)
        assertEquals("les_1", prop.leaderId)
        assertEquals("Always run unit tests", prop.mergedText)
        assertNull(prop.staleReason)
        assertNull(prop.resolvedAt)

        val roundTrip = MemoryDreamProposal.fromJson(prop.toJson())
        assertEquals(prop, roundTrip)

        val list = MemoryDreamProposal.fromJsonList(
            JSONArray().put(raw).put(JSONObject().put("id", "only_id_no_kind")),
        )
        assertEquals(1, list.size)
        assertEquals("drm_near_duplicate_abc123", list[0].id)
    }
}
