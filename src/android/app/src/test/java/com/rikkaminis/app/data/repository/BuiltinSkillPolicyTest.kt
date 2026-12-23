package com.rikkaminis.app.data.repository

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BuiltinSkillPolicyTest {
    @Test
    fun shippedSkillSetIsExactlyTheTwoApprovedBundles() {
        assertEquals(setOf("skill-creator", "github-ops"), BUILTIN_SKILL_IDS)
    }

    @Test
    fun onlyApprovedIdsPassTheBundleGate() {
        assertTrue(isBuiltinSkillId("skill-creator"))
        assertTrue(isBuiltinSkillId("github-ops"))
        assertFalse(isBuiltinSkillId("memory-hygiene"))
        assertFalse(isBuiltinSkillId("semantic-memory"))
        assertFalse(isBuiltinSkillId("cloudflare-fullright-ops"))
        assertFalse(isBuiltinSkillId("user-imported-skill"))
    }
}
