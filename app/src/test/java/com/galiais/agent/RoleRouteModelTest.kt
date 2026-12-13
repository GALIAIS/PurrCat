package com.galiais.agent

import com.galiais.agent.engine.ModelOption
import com.galiais.agent.engine.RoleRouteConfig
import com.galiais.agent.ui.withRoleModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class RoleRouteModelTest {
    private val route = RoleRouteConfig("antigravity", "", "gemini-4-neon", "xhigh")
    private val catalog = listOf(
        ModelOption("pro", "Pro", isDefault = true, efforts = listOf("high", "xhigh"), resolvedModel = "pro-v2"),
        ModelOption("lite", "Lite", efforts = listOf("low", "medium"), resolvedModel = "lite-v1"),
        ModelOption("disabled", "Disabled", efforts = emptyList()),
    )

    @Test fun reapplyingSameModelNeverResetsEffort() {
        assertSame(route, route.withRoleModel("  gemini-4-neon ", emptyList()))
        assertSame(route, route.withRoleModel(route.model, listOf(ModelOption(route.model!!, "Neon"))))
        val automaticModel = route.copy(model = null)
        assertSame(automaticModel, automaticModel.withRoleModel("  ", catalog))
    }

    @Test fun compatibleAliasesUnknownModelsAndDefaultPreserveExplicitEffort() {
        for (id in listOf("pro", "pro-v2", "custom-model", null)) {
            assertEquals(route.copy(model = id), route.withRoleModel(id?.let { " $it " }, catalog))
        }
        assertEquals(route.copy(model = "lite"), route.withRoleModel("lite", emptyList()))
        assertEquals(route.copy(model = null), route.withRoleModel(" ", emptyList()))
        val auto = route.copy(effort = null)
        assertEquals(auto.copy(model = "pro"), auto.withRoleModel("pro", catalog))
    }

    @Test fun onlyKnownIncompatibilityClearsEffortWhenChangingModels() {
        for (id in listOf("lite", "lite-v1", "disabled")) {
            assertEquals(route.copy(model = id, effort = null), route.withRoleModel(id, catalog))
        }
        val limited = listOf(catalog[1].copy(isDefault = true))
        assertEquals(route.copy(model = null, effort = null), route.withRoleModel("", limited))
        val codex = RoleRouteConfig("codex", "proxy", "custom", "none")
        val astra = ModelOption("gpt-6-astra", "Astra", efforts = listOf("none", "high"))
        assertEquals(codex.copy(model = astra.id, effort = null), codex.withRoleModel(astra.id, listOf(astra)))
    }
}
