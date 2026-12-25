package com.galiais.agent

import com.galiais.agent.engine.cancelAllPendingHostApprovals
import com.galiais.agent.engine.cancelPendingHostApproval
import com.galiais.agent.engine.parseElicitationSchema
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class InteractivePopupGuardTest {
    @Test
    fun parseElicitationSchemaSupportsAntigravityMultiQuestionForm() {
        val raw = JSONObject().put(
            "requestedSchema",
            JSONObject()
                .put("type", "object")
                .put("required", JSONArray().put("q1").put("q2"))
                .put(
                    "properties",
                    JSONObject()
                        .put(
                            "q1",
                            JSONObject()
                                .put("type", "string")
                                .put("title", "改造范围")
                                .put(
                                    "oneOf",
                                    JSONArray()
                                        .put(JSONObject().put("const", "1B").put("title", "(Recommended) 仅隔离给 Claude"))
                                        .put(JSONObject().put("const", "1A").put("title", "整台 Ubuntu 改成全美区")),
                                ),
                        )
                        .put(
                            "q2",
                            JSONObject()
                                .put("type", "string")
                                .put("title", "出口线路")
                                .put("enum", JSONArray().put("2A").put("2B").put("2C")),
                        )
                        .put(
                            "q3",
                            JSONObject()
                                .put("type", "array")
                                .put("title", "使用入口")
                                .put(
                                    "items",
                                    JSONObject()
                                        .put("type", "string")
                                        .put("enum", JSONArray().put("CLI").put("Web").put("IDE")),
                                ),
                        ),
                ),
        )

        val fields = parseElicitationSchema(raw)
        assertEquals(3, fields.size)
        assertEquals("enum", fields[0].type)
        assertEquals(listOf("1B", "1A"), fields[0].enumValues)
        assertTrue(fields[0].required)
        assertEquals("enum", fields[1].type)
        assertEquals(listOf("2A", "2B", "2C"), fields[1].enumValues)
        assertEquals("multi_enum", fields[2].type)
        assertEquals(listOf("CLI", "Web", "IDE"), fields[2].enumValues)
    }

    @Test
    fun cancelPendingHostApprovalHelpersAreIdempotentWhenEmpty() {
        cancelPendingHostApproval("hub-nonexistent")
        cancelAllPendingHostApprovals()
    }
}
