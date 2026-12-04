package com.rikkaminis.app.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [gpt62-memory-1204 / M-01] `quote` is the EVIDENCE field.
 *
 * Before this fix the validator read `val quoteOk = quote.isEmpty() || …`, so a
 * model that simply omitted the field — or returned `""` / `"   "` — passed
 * validation, and its paraphrase became a permanent "stable rule" with nothing
 * in the corpus to check it against. The user could no longer tell "the log
 * really says this" from "the model summarised something plausible".
 *
 * Every arm here is a LITERAL answer string, not a value derived from the
 * production constants: the point is to pin the decision, so a future change to
 * the thresholds cannot silently rewrite what these tests mean.
 */
class MemoryMaintenanceQuoteEvidenceTest {

    private fun obs(name: String, text: String) = MemoryMaintenanceModel.SourceObservation(
        name = name,
        hash = MemoryMaintenanceModel.hashOf(text),
        bytes = text.toByteArray(Charsets.UTF_8).size.toLong(),
        entries = 3,
        text = text,
    )

    private val s1 = obs(
        "2026-09-01.md",
        "<!-- 2026-09-01 10:00:00 -->\n## 甲\n用户确认：改门前先跑门\n",
    )
    private val s2 = obs(
        "2026-09-02.md",
        "<!-- 2026-09-02 10:00:00 -->\n## 乙\n纪律：分支隔离\n",
    )

    private fun reasonOf(result: MemoryMaintenanceModel.Validation) =
        (result as MemoryMaintenanceModel.Validation.Rejected).reason

    /** A rule object written out literally, so the shape is visible in the test. */
    private fun ruleJson(text: String, sources: String, quoteField: String): String =
        """{"text":"$text","sources":[$sources],$quoteField}"""

    @Test
    fun missingQuoteField_isRejected() {
        // No `quote` key at all — `optString` used to yield "" and pass.
        val answer = """{"rules":[{"text":"改门前先跑门","sources":["2026-09-01.md"]}]}"""
        val result = MemoryMaintenanceModel.validate(answer, listOf(s1))
        assertTrue(
            "a rule with no quote has no evidence anchor — publishing it would make a " +
                "paraphrase indistinguishable from a sentence the user actually wrote",
            result is MemoryMaintenanceModel.Validation.Rejected,
        )
        assertEquals(
            MemoryMaintenanceModel.RejectReason.NO_VALID_RULES,
            reasonOf(result),
        )
    }

    @Test
    fun emptyQuote_isRejected() {
        val answer = """{"rules":[
            {"text":"改门前先跑门","sources":["2026-09-01.md"],"quote":""}
        ]}""".trimIndent()
        val result = MemoryMaintenanceModel.validate(answer, listOf(s1))
        assertEquals(
            "an empty quote satisfied `quote.isEmpty() || …` — it must not",
            MemoryMaintenanceModel.RejectReason.NO_VALID_RULES,
            reasonOf(result),
        )
    }

    @Test
    fun whitespaceOnlyQuote_isRejected() {
        val answer = """{"rules":[
            {"text":"改门前先跑门","sources":["2026-09-01.md"],"quote":"   \t "}
        ]}""".trimIndent()
        val result = MemoryMaintenanceModel.validate(answer, listOf(s1))
        assertEquals(
            "whitespace is not evidence either; the field is trimmed before the " +
                "containment check, so this must fail closed",
            MemoryMaintenanceModel.RejectReason.NO_VALID_RULES,
            reasonOf(result),
        )
    }

    @Test
    fun quoteNotPresentInAnyDeclaredSource_isRejected() {
        val answer = """{"rules":[
            {"text":"规则","sources":["2026-09-01.md"],"quote":"这句话源文件里没有"}
        ]}""".trimIndent()
        val result = MemoryMaintenanceModel.validate(answer, listOf(s1))
        assertEquals(
            MemoryMaintenanceModel.RejectReason.NO_VALID_RULES,
            reasonOf(result),
        )
    }

    @Test
    fun quoteFoundInOnlySecondSource_doesNotAuthorizeFirstSource() {
        // Every cited source needs its OWN matching evidence; borrowing the
        // second source's quote used to manufacture first-source provenance.
        val answer = """{"rules":[
            {"text":"分支隔离","sources":["2026-09-01.md","2026-09-02.md"],"quote":"纪律：分支隔离"}
        ]}""".trimIndent()
        val result = MemoryMaintenanceModel.validate(answer, listOf(s1, s2))
        assertTrue(result is MemoryMaintenanceModel.Validation.Rejected)
    }

    @Test
    fun separateQuoteForEverySource_isAccepted() {
        val answer = """{"rules":[
            {"text":"分支隔离","sources":["2026-09-01.md","2026-09-02.md"],
             "quotes":{"2026-09-01.md":"改门前先跑门","2026-09-02.md":"纪律：分支隔离"}}
        ]}""".trimIndent()
        val accepted = MemoryMaintenanceModel.validate(answer, listOf(s1, s2)) as MemoryMaintenanceModel.Validation.Accepted
        assertEquals(2, accepted.rules.single().evidence.size)
    }

    @Test
    fun aParaphraseWithARealQuoteIsStillAccepted() {
        // The rule text need NOT equal the quote: the contract is "this rule is
        // anchored in the source", not "the rule is a verbatim sentence".
        val answer = """{"rules":[
            {"text":"改代码前先跑门禁","sources":["2026-09-01.md"],"quote":"改门前先跑门"}
        ]}""".trimIndent()
        val result = MemoryMaintenanceModel.validate(answer, listOf(s1))
        val accepted = result as MemoryMaintenanceModel.Validation.Accepted
        assertEquals(1, accepted.rules.size)
        assertEquals("改代码前先跑门禁", accepted.rules[0].text)
    }

    @Test
    fun oneUnexcitedRule_doesNotPoisonTheEvidencedOne() {
        // The mixed answer: the bad rule must be dropped and the good one kept
        // — a stricter quote rule must not turn one bad rule into a lost batch.
        val answer = """{"rules":[
            {"text":"改门前先跑门","sources":["2026-09-01.md"],"quote":"改门前先跑门"},
            {"text":"模型自己编的规则","sources":["2026-09-01.md"],"quote":""},
            {"text":"另一个没有引文的规则","sources":["2026-09-02.md"]}
        ]}""".trimIndent()
        val result = MemoryMaintenanceModel.validate(answer, listOf(s1, s2))
        val accepted = result as MemoryMaintenanceModel.Validation.Accepted
        assertEquals(
            "only the rule carrying a real quote may survive",
            1,
            accepted.rules.size,
        )
        assertEquals("改门前先跑门", accepted.rules[0].text)
    }

    @Test
    fun quoteMatchingOnlyTheRuleTextIsNotEnough() {
        // The tempting shortcut: "the quote appears in the rule I wrote, so it
        // is fine". It is not — the quote must be in the SOURCE.
        val answer = """{"rules":[
            {"text":"这句只在规则里出现","sources":["2026-09-01.md"],"quote":"这句只在规则里出现"}
        ]}""".trimIndent()
        val result = MemoryMaintenanceModel.validate(answer, listOf(s1))
        assertEquals(
            MemoryMaintenanceModel.RejectReason.NO_VALID_RULES,
            reasonOf(result),
        )
    }
}
