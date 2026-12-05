package com.rikkaminis.app.sandbox.offload

import org.junit.Assert.*
import org.junit.Test

class SessionHistoryArgumentsTest {
    private val id = "11111111-1111-4111-8111-111111111111"
    private fun problem(vararg tokens: String): String? {
        val raw = tokens.toList()
        val args = OffloadArgs(raw, booleanFlags = setOf("full", "async", "wait", "help", "h", "dry-run"))
        val sub = args.positional.firstOrNull() ?: "list"
        return sessionsOptionProblem(sub, args) ?: sessionHistoryArgumentsProblem(sub, raw, args)
    }
    @Test fun explicitDeleteAndDryRunAreAvailableWithoutConfirmation() {
        assertNull(problem("delete", "--ids", id))
        assertNull(problem("delete", "--ids=$id", "--dry-run", "--compact"))
        assertNull(problem("--quiet", "delete", "--ids", "$id,$id"))
    }
    @Test fun absentEmptyPrefixPathWildcardAndExtraPositionalsAreRejected() {
        for (raw in listOf(listOf("delete"), listOf("delete", "--ids"), listOf("delete", "--ids", ""),
            listOf("delete", "--ids", "$id,"), listOf("delete", "--ids", id.take(8)),
            listOf("delete", "--ids", "../$id"), listOf("delete", "--ids", "*"),
            listOf("delete", "--ids", id, "extra"), listOf("delete", "--ids", id, "delete")))
            assertNotNull(raw.toString(), problem(*raw.toTypedArray()))
    }
    @Test fun typoForceAllConfirmationAndDuplicateOptionsHaveNoFallback() {
        for (flag in listOf("--all", "--force", "--yes", "--confirm", "--protect-days", "--isd"))
            assertNotNull(flag, problem("delete", "--ids", id, flag))
        assertNotNull(problem("delete", "--ids", id, "--ids", id))
        assertNotNull(problem("delete", "--ids", id, "--dry-run=false"))
    }
    @Test fun candidatesGrammarIsStrictAndHasNoDestructiveOption() {
        assertNull(problem("candidates", "--limit", "100"))
        assertNotNull(problem("candidates", "--limit", "0"))
        assertNotNull(problem("candidates", "--limit", "237"))
        assertNotNull(problem("candidates", "--cursor", "nonsense"))
        assertNotNull(problem("candidates", "--dry-run"))
    }
    @Test fun existingFourCommandOptionContractsStayTheSame() {
        assertNull(problem("list", "--limit", "100"))
        assertNull(problem("search", "--keywords", "python"))
        assertNull(problem("messages", "--id", id, "--full"))
        assertNull(problem("send", "--prompt", "hi", "--async"))
        assertNotNull(problem("list", "--kewords", "python"))
    }
}
