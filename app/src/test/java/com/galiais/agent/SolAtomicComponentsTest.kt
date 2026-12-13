package com.galiais.agent

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.galiais.agent.engine.ThemePresetCatalog
import com.galiais.agent.ui.designOf
import com.galiais.agent.ui.ds.*
import com.galiais.agent.ui.galiaisColors
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class SolAtomicComponentsTest {
    private val ui = File("src/main/java/com/galiais/agent/ui").let {
        if (it.isDirectory) it else File("app", it.path)
    }

    @Test fun disabledAndBusyActionsNeverAcquirePressedColors() {
        val colors = SolResolvedToneColors(Color.White, Color.Black, null, Color.Gray)
        for (enabled in listOf(false, true)) for (loading in listOf(false, true)) {
            val state = SolActionState(enabled, loading)
            assertEquals(enabled && !loading, state.interactive)
            assertEquals(Color.White, state.background(colors, pressed = false))
            assertEquals(if (enabled && !loading) Color.Gray else Color.White, state.background(colors, pressed = true))
        }
    }

    @Test fun textSizesKeepTheActionEmphasisAndRespectContentRoles() {
        assertEquals(SolTextRole.ActionSmall, SolSize.Xs.labelRole)
        assertEquals(SolTextRole.Action, SolSize.Sm.labelRole)
        assertEquals(SolTextRole.Action, SolSize.Md.labelRole)
        assertEquals(SolTextRole.ActionLarge, SolSize.Lg.labelRole)
        SolSize.entries.forEach { assertEquals(FontWeight.SemiBold, it.labelRole.emphasis) }
        assertNull(SolTextRole.Body.emphasis)
        assertNull(SolTextRole.Supporting.emphasis)
        assertNull(SolTextRole.Caption.emphasis)
    }

    @Test fun zeroAndUnknownProgressRemainDistinct() {
        for (invalid in listOf(null, Float.NaN, Float.NEGATIVE_INFINITY, Float.POSITIVE_INFINITY)) {
            assertNull(normalizedSolProgress(invalid))
        }
        assertEquals(0f, normalizedSolProgress(-1f)!!, 0f)
        assertEquals(0f, normalizedSolProgress(0f)!!, 0f)
        assertEquals(0.001f, normalizedSolProgress(0.001f)!!, 0f)
        assertEquals(1f, normalizedSolProgress(7f)!!, 0f)
    }

    @Test fun surfaceRolesPreserveExplicitColorsAndEmbeddedCardRulesForEveryTheme() {
        for (preset in ThemePresetCatalog.PRESETS) for (dark in listOf(false, true)) {
            val g = galiaisColors(preset.config, dark)
            val d = designOf(preset.config, dark)
            for (role in SolSurfaceRole.entries) for (flat in listOf(true, false)) {
                val token = resolveSolSurfaceTokens(g, d, role, flat)
                assertNotEquals(preset.id, Color.Unspecified, token.background)
                assertTrue(preset.id, token.width > 0.dp)
                val custom = resolveSolSurfaceTokens(g, d, role, flat, Color.Magenta, Color.Cyan)
                assertEquals(Color.Magenta, custom.background)
                assertEquals(Color.Cyan, custom.border)
                when (role) {
                    SolSurfaceRole.Canvas -> assertNull(token.border)
                    SolSurfaceRole.Code -> assertEquals(g.codeBorder, token.border)
                    SolSurfaceRole.Card -> {
                        if (flat) assertNotNull(token.border)
                        assertNull(resolveSolSurfaceTokens(g, d, role, flat, Color.Transparent).border)
                    }
                    SolSurfaceRole.Subtle -> assertEquals(g.surfaceSubtle, token.background)
                    SolSurfaceRole.Filled -> assertEquals(g.surfaceFilled, token.background)
                    SolSurfaceRole.Elevated -> assertEquals(if (dark) g.surfaceElevated else Color.White, token.background)
                }
            }
        }
    }

    @Test fun catalogAllowsOnlyAcyclicReferencesWithinOrBelowEachLayer() {
        val all = SolComponentRegistry.all
        val finished = mutableSetOf<String>()
        val path = linkedSetOf<String>()
        fun visit(spec: SolComponentSpec) {
            if (spec.id in finished) return
            assertTrue("Cycle ${path.joinToString(" -> ")} -> ${spec.id}", path.add(spec.id))
            assertEquals(spec.id, spec.dependencies.distinct(), spec.dependencies)
            for (id in spec.dependencies) {
                val child = requireNotNull(SolComponentRegistry.find(id)) { "Missing ${spec.id} -> $id" }
                assertEquals(id, child.id)
                assertTrue("${spec.id} -> $id", child.layer.ordinal <= spec.layer.ordinal)
                assertTrue(spec in SolComponentRegistry.dependentsOf(id))
                visit(child)
            }
            path.remove(spec.id)
            finished += spec.id
        }
        all.forEach(::visit)
        assertEquals(all.size, finished.size)
        listOf("approval-frame", "card-header", "label-block", "text").zipWithNext { parent, child ->
            assertTrue("sol-$child" in SolComponentRegistry.find("sol-$parent")!!.dependencies)
        }
        for (layer in SolComponentLayer.entries) {
            val group = SolComponentRegistry.byLayer(layer)
            assertEquals(group, SolComponentRegistry.search(layer.shortCode))
            assertTrue(SolComponentRegistry.search(layer.label).containsAll(group))
        }
        assertEquals("sol-button", SolComponentRegistry.search("L2 原子组件 SolButton solid").single().id)
        assertEquals("sol-text", SolComponentRegistry.forSduiNode("text")?.id)
        assertTrue(SolComponentRegistry.dependentsOf("unknown").isEmpty())
    }

    /**
     * Check direct calls between the registered top-level Kotlin functions.
     * Helpers shared by more than one public component belong to each caller.
     */
    @Test fun registeredCallsAreDeclaredAndRespectLayerBoundaries() {
        val owners = buildMap<String, String> {
            for (spec in SolComponentRegistry.all) {
                for (name in spec.name.split(" / ")) put(name.substringAfterLast('.'), spec.id)
            }
            put("SolCardBody", "sol-card")
            put("SolCardFooter", "sol-card")
            put("SolSwitchVisual", "sol-switch")
            put("rememberSolDisclosureState", "sol-disclosure-state")
            put("solVerticalScrollFade", "sol-scroll-edge-fade")
        }
        val shared = mapOf(
            "SolLabeledButton" to listOf("sol-button"),
            "SolBadgeLabel" to listOf("sol-badge"),
            "SolFloatingNotice" to listOf("sol-toast-stack"),
            "SolFeedbackIcon" to listOf("sol-toast-stack", "sol-banner", "sol-callout"),
            "SolSettingsRow" to listOf("sol-settings-toggle", "sol-settings-link"),
        )
        val function = Regex("""(?m)^(?:(?:private|internal) )?fun (?:<[^>]+> )?(?:Modifier\.)?(\w+)\(([\s\S]*?)(?=^}|^(?:(?:private|internal) )?(?:fun |class |data class |object )|\z)""")
        val call = Regex("""\b(\w+)\s*\(""")
        val comments = Regex("""/\*[\s\S]*?\*/|//[^\n]*""")
        val covered = mutableSetOf<String>()
        for (file in ui.resolve("ds").listFiles()!!.filter { it.extension == "kt" }) {
            val code = file.readText().replace(comments, "")
            for (match in function.findAll(code)) {
                val (name, body) = match.destructured
                for (id in shared[name] ?: listOfNotNull(owners[name])) {
                    val spec = SolComponentRegistry.find(id)!!
                    covered += id
                    for (use in call.findAll(body)) {
                        val child = owners[use.groupValues[1]] ?: continue
                        if (child == id) continue
                        assertTrue("${file.name} $name must declare $id -> $child", child in spec.dependencies)
                    }
                }
            }
        }
        val views = SolComponentRegistry.all.filter { it.layer.ordinal >= SolComponentLayer.ATOMS.ordinal }
        assertEquals(emptyList<String>(), views.map { it.id }.filterNot(covered::contains))
    }

    @Test fun legacyControlsKeepOneInteractionOwnerAndAllSamplesAreReachable() {
        val components = ui.resolve("Components.kt").readText()
        val primitives = ui.resolve("UiPrimitives.kt").readText()
        val wrappers = mapOf(
            "TagPill" to "SolBadgeLabel", "SelectableChip" to "SolChip",
            "PrimaryPillButton" to "SolLabeledButton", "SecondaryPillButton" to "SolLabeledButton",
            "CompactActionButton" to "SolLabeledButton", "StatusProgressArc" to "SolProgressArc",
            "CrispCard" to "SolSurface", "SettingsNavRow" to "SolSettingsLink",
            "SettingsToggleRow" to "SolSettingsToggle", "SearchBar" to "SolSearchField",
            "GaliaisCheckbox" to "SolCheckbox", "GaliaisSwitch" to "SolSwitch", "GaliaisRadio" to "SolRadio",
        )
        for ((name, target) in wrappers) {
            val source = if (name == "CompactActionButton") primitives else components
            val body = source.substringAfter("fun $name(", "").substringBefore("\n}")
            assertTrue("$name -> $target", body.contains("$target("))
            for (duplicate in listOf(".clickable(", ".toggleable(", ".selectable(", "BasicTextField(", "Canvas(")) {
                assertFalse("$name duplicates $duplicate", body.contains(duplicate))
            }
        }
        val samples = ui.resolve("SolComponentSamples.kt").readText()
        for (spec in SolComponentRegistry.all) assertTrue(spec.id, "\"${spec.id}\"" in samples)
    }
}
