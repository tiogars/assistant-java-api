package fr.tiogars.domaintemplate.domains.assistant;

import java.util.List;

import fr.tiogars.domaintemplate.domains.assistant.AssistantState.Block;
import fr.tiogars.domaintemplate.domains.assistant.AssistantState.Classification;
import fr.tiogars.domaintemplate.domains.assistant.AssistantState.Discussion;
import fr.tiogars.domaintemplate.domains.assistant.AssistantState.Note;
import fr.tiogars.domaintemplate.domains.assistant.AssistantState.Project;
import fr.tiogars.domaintemplate.domains.assistant.AssistantState.Revision;
import fr.tiogars.domaintemplate.domains.assistant.AssistantState.Task;

final class AssistantFixtures {
    static final String PROJECT = "10000000-0000-4000-8000-000000000001";
    static final String CATEGORY = "20000000-0000-4000-8000-000000000001";
    static final String TAG = "20000000-0000-4000-8000-000000000002";
    static final String NOTE = "30000000-0000-4000-8000-000000000001";
    static final String BLOCK = "40000000-0000-4000-8000-000000000001";
    static final String DISCUSSION = "50000000-0000-4000-8000-000000000001";
    static final String MESSAGE = "60000000-0000-4000-8000-000000000001";
    static final String TASK = "70000000-0000-4000-8000-000000000001";
    static final String NOW = "2026-12-06T18:00:00Z";

    private AssistantFixtures() { }

    static AssistantState rich() {
        Revision revision = revision(1, "First note", "Durable content");
        return new AssistantState(new AssistantState.Profile("Alice", "Europe/Paris"),
                List.of(AssistantState.initial().projects().get(0), AssistantState.initial().projects().get(1),
                        new Project(PROJECT, "personnel", "Voyage", "A real project", false, false)),
                List.of(note(revision, List.of(revision), false)),
                List.of(new Classification(CATEGORY, "personnel", "category", "Voyages"),
                        new Classification(TAG, "personnel", "tag", "Priorité")),
                List.of(new Discussion(DISCUSSION, "personnel", PROJECT, "Travel", "Plan a trip", List.of())),
                List.of(new Task(TASK, "personnel", PROJECT, "Review", "Review the notes",
                        "weekly", "18:00", "5", "Europe/Paris", false)));
    }

    static Revision revision(int version, String title, String text) {
        return new Revision(version, title, List.of(new Block(BLOCK, "text", text, null)), CATEGORY, List.of(TAG), NOW);
    }

    static Note note(Revision revision, List<Revision> history, boolean deleted) {
        return new Note(NOTE, "personnel", PROJECT, deleted, revision.version(), revision.title(), revision.blocks(),
                revision.category(), revision.tags(), revision.updatedAt(), history);
    }

    static AssistantState notes(AssistantState state, List<Note> notes) {
        return new AssistantState(state.profile(), state.projects(), notes, state.classifications(),
                state.discussions(), state.tasks());
    }

    static AssistantState archive(AssistantState state, boolean archived, boolean paused) {
        return new AssistantState(state.profile(), state.projects().stream().map(p -> p.id().equals(PROJECT)
                ? new Project(p.id(), p.workspace(), p.name(), p.description(), archived, false) : p).toList(),
                state.notes(), state.classifications(), state.discussions(), state.tasks().stream().map(t ->
                    new Task(t.id(), t.workspace(), t.project(), t.name(), t.instructions(), t.recurrence(),
                            t.time(), t.weekday(), t.timezone(), paused)).toList());
    }
}
