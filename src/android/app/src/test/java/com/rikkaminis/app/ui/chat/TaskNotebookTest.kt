package com.rikkaminis.app.ui.chat

import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TaskNotebookTest {
    @get:Rule val folder = TemporaryFolder()
    private val phase = NotePhase.Verify
    private val plan = PhasePlan("source", "test log", "failed test")
    private val template = TaskTemplate("Release", "Codex", mapOf(phase to plan))
    private val target = NoteTarget("app", "ab12")
    private val result = PhaseResult("3 passed", "logs/unit.txt\nlogs/items.json")
    private val note = TaskNote(template, target, mapOf(phase to result), "inspect logs", "do not publish")
    private val checked = note.markChecked(phase)

    @Test
    fun verificationRequiresTargetAndEvidence() {
        for (partial in listOf(NoteTarget(), NoteTarget("app"), NoteTarget(commit = "ab12"))) {
            val draft = note.copy(target = partial)
            assertEquals(draft, draft.markChecked(phase))
        }
        val blank = note.withResult(phase, PhaseResult("  ", "logs"))
        assertEquals(blank, blank.markChecked(phase))
        assertEquals(note, note.markChecked(NotePhase.Change))
        assertEquals(target, checked.results.getValue(phase).checkedOn)
    }

    @Test
    fun staleResultsRetainTheirOriginalTargetUntilExplicitlyRechecked() {
        for (newTarget in listOf(target.copy(commit = "ef34"), target.copy(repository = "fork"))) {
            val changed = checked.copy(target = newTarget)
            val previous = changed.results.getValue(phase)
            assertEquals(target, previous.checkedOn)
            assertNotEquals(newTarget, previous.checkedOn)
            val handoff = changed.handoff { "•" }
            for (field in listOf(
                newTarget.repository, newTarget.commit, target.repository, target.commit,
                plan.input, plan.output, plan.stop, result.evidence, result.artifacts,
                note.next, note.avoid, template.executor, template.goal,
            )) assertTrue(handoff.contains(field))
            assertEquals(newTarget, changed.markChecked(phase).results.getValue(phase).checkedOn)
        }
    }

    @Test
    fun editingThePlanOrEvidenceInvalidatesOnlyAffectedSteps() {
        val two = checked.withResult(NotePhase.Deliver, result).markChecked(NotePhase.Deliver)
        val revised = two.withTemplate(template.copy(phases = mapOf(phase to plan.copy(stop = "changed"))))
        assertNull(revised.results.getValue(phase).checkedOn)
        assertEquals(target, revised.results.getValue(NotePhase.Deliver).checkedOn)
        assertEquals(target, two.withTemplate(template).results.getValue(phase).checkedOn)
        val edited = two.withResult(phase, two.results.getValue(phase).copy(artifacts = "moved"))
        assertNull(edited.results.getValue(phase).checkedOn)
        val reassigned = two.withTemplate(template.copy(executor = "another executor"))
        assertTrue(reassigned.results.values.all { it.checkedOn == null })
    }

    @Test
    fun savedTemplatesShareOnlyPlansAndDeletingAChatDoesNotDeleteTheTemplate() = runBlocking {
        val dir = folder.root
        val a = TaskNotebookStore.open(dir, "a")
        val library = mapOf(template.goal to template)
        a.save(checked, library)
        a.close()
        val b = TaskNotebookStore.open(dir, "b")
        assertEquals(TaskNote(), b.note)
        assertEquals(library, b.templates)
        val reused = b.note.withTemplate(b.templates.getValue(template.goal))
        assertTrue(reused.results.isEmpty())
        assertFalse(reused.target.specified)
        assertTrue(reused.next.isEmpty() && reused.avoid.isEmpty())
        b.save(reused, library)
        b.close()
        val reopened = TaskNotebookStore.open(dir, "a")
        assertEquals(checked, reopened.note)
        TaskNotebookStore.removeSession(dir, "a")
        reopened.save(checked, library)
        val deleted = TaskNotebookStore.open(dir, "a")
        assertEquals(TaskNote(), deleted.note)
        assertEquals(library, deleted.templates)
        assertEquals(reused, TaskNotebookStore.open(dir, "b").note)
    }

    @Test
    fun editingRapidlyAndReopeningKeepsLastEditAndRejectsStaleOwner() = runBlocking {
        val dir = folder.root
        val old = TaskNotebookStore.open(dir, "../outside")
        repeat(80) { old.save(note.copy(next = it.toString()), emptyMap()) }
        val fresh = TaskNotebookStore.open(dir, "../outside")
        assertEquals("79", fresh.note.next)
        old.save(note.copy(next = "obsolete"), emptyMap())
        old.close()
        fresh.save(checked, emptyMap())
        assertEquals(checked, TaskNotebookStore.open(dir, "../outside").note)
        assertEquals(1, dir.listFiles()!!.size)
    }

    @Test
    fun independentTemplateChangesDoNotOverwriteOtherSessions() = runBlocking {
        val dir = folder.root
        val a = TaskNotebookStore.open(dir, "a")
        val b = TaskNotebookStore.open(dir, "b")
        val other = template.copy(goal = "Build")
        a.save(note, mapOf(template.goal to template))
        b.save(TaskNote(other), mapOf(other.goal to other))
        val both = TaskNotebookStore.open(dir, "c")
        assertEquals(setOf(template.goal, other.goal), both.templates.keys)
        both.save(both.note, both.templates - template.goal)
        assertEquals(mapOf(other.goal to other), TaskNotebookStore.open(dir, "d").templates)
    }

    @Test
    fun corruptedNotesAreNotReplacedByEmptyData() = runBlocking {
        val dir = folder.root
        TaskNotebookStore.open(dir, "a").save(note, emptyMap())
        val reopened = TaskNotebookStore.open(dir, "a")
        assertEquals(note, reopened.note)
        val file = dir.listFiles()!!.single()
        file.writeText("{")
        assertTrue(runCatching { TaskNotebookStore.open(dir, "a") }.isFailure)
        assertEquals("{", file.readText())
    }

    @Test
    fun unreadableLibraryIsNotSilentlyOverwritten() = runBlocking {
        val dir = folder.root
        val file = File(dir, "templates.json")
        file.writeText("broken")
        assertTrue(runCatching { TaskNotebookStore.open(dir, "a") }.isFailure)
        assertEquals("broken", file.readText())
    }
}
