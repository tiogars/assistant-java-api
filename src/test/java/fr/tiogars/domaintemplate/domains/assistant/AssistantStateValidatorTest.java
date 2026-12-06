package fr.tiogars.domaintemplate.domains.assistant;

import static fr.tiogars.domaintemplate.domains.assistant.AssistantFixtures.BLOCK;
import static fr.tiogars.domaintemplate.domains.assistant.AssistantFixtures.CATEGORY;
import static fr.tiogars.domaintemplate.domains.assistant.AssistantFixtures.MESSAGE;
import static fr.tiogars.domaintemplate.domains.assistant.AssistantFixtures.NOW;
import static fr.tiogars.domaintemplate.domains.assistant.AssistantFixtures.PROJECT;
import static fr.tiogars.domaintemplate.domains.assistant.AssistantFixtures.TAG;
import static fr.tiogars.domaintemplate.domains.assistant.AssistantFixtures.archive;
import static fr.tiogars.domaintemplate.domains.assistant.AssistantFixtures.note;
import static fr.tiogars.domaintemplate.domains.assistant.AssistantFixtures.notes;
import static fr.tiogars.domaintemplate.domains.assistant.AssistantFixtures.revision;
import static fr.tiogars.domaintemplate.domains.assistant.AssistantFixtures.rich;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;

import org.junit.jupiter.api.Test;

import fr.tiogars.domaintemplate.domains.assistant.AssistantState.Block;
import fr.tiogars.domaintemplate.domains.assistant.AssistantState.Classification;
import fr.tiogars.domaintemplate.domains.assistant.AssistantState.Discussion;
import fr.tiogars.domaintemplate.domains.assistant.AssistantState.Message;
import fr.tiogars.domaintemplate.domains.assistant.AssistantState.Note;
import fr.tiogars.domaintemplate.domains.assistant.AssistantState.Project;
import fr.tiogars.domaintemplate.domains.assistant.AssistantState.Revision;

class AssistantStateValidatorTest {
    private final AssistantStateValidator validator = new AssistantStateValidator();

    @Test
    void completeStateAcceptsEditsTrashAndAppendOnlyRestoration() {
        AssistantState state = rich();
        assertDoesNotThrow(() -> validator.validate(AssistantState.initial(), state));
        Revision second = revision(2, "Second note", "Updated");
        AssistantState edited = notes(state, List.of(note(second, List.of(state.notes().getFirst().snapshot(), second), false)));
        assertDoesNotThrow(() -> validator.validate(state, edited));
        Revision restored = revision(3, "First note", "Durable content");
        AssistantState restoration = notes(edited, List.of(note(restored,
                List.of(state.notes().getFirst().snapshot(), second, restored), false)));
        assertDoesNotThrow(() -> validator.validate(edited, restoration));
        AssistantState trashed = notes(state, List.of(note(state.notes().getFirst().snapshot(),
                state.notes().getFirst().revisions(), true)));
        assertDoesNotThrow(() -> validator.validate(state, trashed));
        assertDoesNotThrow(() -> validator.validate(trashed, state));
        assertEquals(409, rejected(trashed, edited).status());
    }

    @Test
    void revisionsCannotBeOverwrittenSkippedOrHardDeleted() {
        AssistantState state = rich();
        Revision forged = revision(1, "Forged history", "Rewritten");
        assertEquals(409, rejected(state, notes(state, List.of(note(forged, List.of(forged), false)))).status());
        Revision second = revision(2, "Edited", "Updated");
        Revision third = revision(3, "Edited again", "Updated again");
        assertEquals(409, rejected(state, notes(state, List.of(note(third,
                List.of(state.notes().getFirst().snapshot(), second, third), false)))).status());
        assertEquals(409, rejected(state, notes(state, List.of())).status());
        Revision noRevision = revision(1, "Edited", "Updated");
        assertThrows(AssistantProblem.class, () -> validator.validate(state,
                notes(state, List.of(note(noRevision, state.notes().getFirst().revisions(), false)))));
    }

    @Test
    void spaceAndIdentityCannotBeMovedOrForged() {
        AssistantState state = rich();
        Note note = state.notes().getFirst();
        Note moved = new Note(note.id(), "societe", "societe-default", false, note.version(), note.title(),
                note.blocks(), "", List.of(), note.updatedAt(), note.revisions());
        assertThrows(AssistantProblem.class, () -> validator.validate(state, notes(state, List.of(moved))));
        AssistantState crossProject = new AssistantState(state.profile(), state.projects(), List.of(new Note(
                note.id(), "personnel", "societe-default", false, note.version(), note.title(), note.blocks(),
                note.category(), note.tags(), note.updatedAt(), note.revisions())),
                state.classifications(), state.discussions(), state.tasks());
        assertEquals(422, rejected(state, crossProject).status());
        AssistantState crossCategory = new AssistantState(state.profile(), state.projects(), state.notes(),
                List.of(new Classification(CATEGORY, "societe", "category", "Voyages"),
                        state.classifications().get(1)), state.discussions(), state.tasks());
        assertEquals(409, rejected(state, crossCategory).status());
        AssistantState forgedDefault = new AssistantState(state.profile(),
                state.projects().stream().map(p -> p.id().equals(PROJECT)
                        ? new Project(p.id(), p.workspace(), p.name(), p.description(), false, true) : p).toList(),
                state.notes(), state.classifications(), state.discussions(), state.tasks());
        assertEquals(422, rejected(state, forgedDefault).status());
        AssistantState missingDefault = new AssistantState(state.profile(), List.of(state.projects().getLast()),
                state.notes(), state.classifications(), state.discussions(), state.tasks());
        assertEquals(422, rejected(state, missingDefault).status());
    }

    @Test
    void classificationDeletionCleansCurrentReferencesButKeepsHistoryEvenWhenArchived() {
        AssistantState state = archive(rich(), true, true);
        Note note = state.notes().getFirst();
        Note cleaned = new Note(note.id(), note.workspace(), note.project(), note.deleted(), note.version(),
                note.title(), note.blocks(), "", List.of(), note.updatedAt(), note.revisions());
        AssistantState after = new AssistantState(state.profile(), state.projects(), List.of(cleaned),
                List.of(), state.discussions(), state.tasks());
        assertDoesNotThrow(() -> validator.validate(state, after));
        assertEquals(note.revisions(), after.notes().getFirst().revisions());
        AssistantState reused = new AssistantState(after.profile(), after.projects(), after.notes(),
                List.of(new Classification(CATEGORY, "societe", "tag", "Reused")), after.discussions(), after.tasks());
        assertEquals(409, rejected(after, reused).status());
    }

    @Test
    void archiveSuspendsTasksAndRejectsChildWritesAndAutomaticResume() {
        AssistantState state = rich();
        AssistantState archived = archive(state, true, true);
        assertDoesNotThrow(() -> validator.validate(state, archived));
        assertEquals(422, rejected(state, archive(state, true, false)).status());
        Revision second = revision(2, "Changed", "Edited");
        AssistantState edited = notes(archived, List.of(note(second,
                List.of(state.notes().getFirst().snapshot(), second), false)));
        assertEquals(409, rejected(archived, edited).status());
        assertEquals(409, rejected(state, edited).status());
        assertEquals(409, rejected(archived, archive(archived, false, false)).status());
        assertDoesNotThrow(() -> validator.validate(archived, archive(archived, false, true)));
    }

    @Test
    void messagesAreAppendOnlyAndDiscussionProjectCannotChange() {
        AssistantState state = rich();
        Discussion old = state.discussions().getFirst();
        Discussion discussion = new Discussion(old.id(), old.workspace(), old.project(), old.title(), old.subject(),
                List.of(new Message(MESSAGE, "A real message", NOW)));
        AssistantState sent = discussions(state, discussion);
        assertDoesNotThrow(() -> validator.validate(state, sent));
        assertEquals(409, rejected(sent, state).status());
        Discussion rewritten = new Discussion(old.id(), old.workspace(), old.project(), old.title(), old.subject(),
                List.of(new Message(MESSAGE, "Rewritten", NOW)));
        assertEquals(409, rejected(sent, discussions(sent, rewritten)).status());
        Discussion moved = new Discussion(old.id(), old.workspace(), "personnel-default", old.title(), old.subject(), List.of());
        assertEquals(409, rejected(state, discussions(state, moved)).status());
    }

    @Test
    void contentLimitsMediaAndDuplicateNormalizedClassificationAreValidated() {
        AssistantState state = rich();
        Revision media = new Revision(1, "Media", List.of(new Block(BLOCK, "link", "https://user:secret@example.com", null)),
                CATEGORY, List.of(TAG), NOW);
        assertEquals(422, rejected(AssistantState.initial(), notes(state, List.of(note(media, List.of(media), false)))).status());
        Revision huge = revision(1, "Huge", "x".repeat(100_001));
        assertEquals(422, rejected(AssistantState.initial(), notes(state, List.of(note(huge, List.of(huge), false)))).status());
        AssistantState duplicate = new AssistantState(state.profile(), state.projects(), state.notes(),
                List.of(state.classifications().getFirst(), state.classifications().getLast(),
                        new Classification("20000000-0000-4000-8000-000000000003", "personnel", "category", "VOYAGES")),
                state.discussions(), state.tasks());
        assertEquals(422, rejected(state, duplicate).status());
        AssistantState unnormalized = new AssistantState(state.profile(), state.projects(), state.notes(),
                List.of(new Classification(CATEGORY, "personnel", "category", "Deux\u00a0 mots"),
                        state.classifications().getLast()), state.discussions(), state.tasks());
        assertEquals(422, rejected(state, unnormalized).status());
        Revision malformedId = new Revision(1, "Invalid block", List.of(new Block("1-1-1-1-1", "text", "text", null)),
                CATEGORY, List.of(TAG), NOW);
        assertEquals(422, rejected(AssistantState.initial(),
                notes(state, List.of(note(malformedId, List.of(malformedId), false)))).status());
    }

    private AssistantState discussions(AssistantState state, Discussion discussion) {
        return new AssistantState(state.profile(), state.projects(), state.notes(), state.classifications(),
                List.of(discussion), state.tasks());
    }

    private AssistantProblem rejected(AssistantState before, AssistantState after) {
        return assertThrows(AssistantProblem.class, () -> validator.validate(before, after));
    }
}
