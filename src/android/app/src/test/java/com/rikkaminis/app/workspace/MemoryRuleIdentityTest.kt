package com.rikkaminis.app.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class MemoryRuleIdentityTest {
    @Test fun trimsOnlyEdgesAndNormalizesLineEndings() {
        assertEquals("alpha\nbeta", MemoryRuleIdentity.canonicalText(" \r\nalpha\r\nbeta\r\n "))
        assertEquals(MemoryRuleIdentity.idFor("alpha\nbeta"), MemoryRuleIdentity.idFor("\talpha\rbeta\n"))
    }

    @Test fun digestUsesStableUtf8Sha256() {
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", MemoryRuleIdentity.idFor("abc"))
        assertEquals(64, MemoryRuleIdentity.idFor("保留规则").length)
        assertEquals(MemoryRuleIdentity.idFor("规则"), MemoryRuleIdentity.idFor(" 规则\r\n"))
    }

    @Test fun caseIsNotSemanticNoise() {
        assertNotEquals(MemoryRuleIdentity.idFor("Token"), MemoryRuleIdentity.idFor("token"))
    }

    @Test fun punctuationIsNotDiscarded() {
        assertNotEquals(MemoryRuleIdentity.idFor("--api-key"), MemoryRuleIdentity.idFor("--api_key"))
    }

    @Test fun internalSpacesAndCodeLiteralsArePreserved() {
        assertNotEquals(MemoryRuleIdentity.idFor("value = \"a  b\""), MemoryRuleIdentity.idFor("value = \"a b\""))
        assertEquals("a  b\n c", MemoryRuleIdentity.canonicalText(" a  b\n c "))
    }
}
