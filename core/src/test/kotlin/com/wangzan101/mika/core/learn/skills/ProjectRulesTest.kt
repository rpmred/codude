package com.wangzan101.mika.core.learn.skills

import org.junit.Assert.*
import org.junit.Test

class ProjectRulesTest {
    @Test fun onlyExplicitRulesBecomeManualCandidatesWithoutNeighboringSecretsOrExecutableFiles() {
        val rules = listOf("CLAUDE.md", "AGENTS.md", ".cursor/rules/test.mdc", ".codex/prompts/build.md", ".claude/rules/build.md")
        val tree = (rules + listOf(".env", ".codex/auth.json", ".cursor/rules/go.sh", ".claude/rules/../../secret.md"))
            .associateWith { "Use this instruction from $it".encodeToByteArray() }
        val candidates = SkillDiscovery.projectRules(tree)
        assertEquals(rules.toSet(), candidates.map { it.path }.toSet())
        assertEquals(rules.size, candidates.map { it.name }.toSet().size)
        assertTrue(candidates.all { it.files.isEmpty() && it.manualOnly && it.blocked == null })
    }
}
