package fr.tiogars.domaintemplate.domains.assistant;

import java.net.URI;
import java.time.Instant;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

import org.springframework.stereotype.Component;

import fr.tiogars.domaintemplate.domains.assistant.AssistantState.Block;
import fr.tiogars.domaintemplate.domains.assistant.AssistantState.Classification;
import fr.tiogars.domaintemplate.domains.assistant.AssistantState.Discussion;
import fr.tiogars.domaintemplate.domains.assistant.AssistantState.Note;
import fr.tiogars.domaintemplate.domains.assistant.AssistantState.Project;
import fr.tiogars.domaintemplate.domains.assistant.AssistantState.Revision;
import fr.tiogars.domaintemplate.domains.assistant.AssistantState.Task;

/** Validates both a document and its transition; a valid snapshot alone is insufficient. */
@Component
public class AssistantStateValidator {
    private static final Set<String> WORKSPACES = Set.of("personnel", "societe");
    private static final Set<String> BLOCK_TYPES = Set.of("text", "checklist", "link", "image", "video");
    private static final int ENTITY_LIMIT = 10_000;

    public void validate(AssistantState before, AssistantState after) {
        require(after != null && after.profile() != null, "Profile is required.");
        bounded(after.profile().name(), 80, "Profile name");
        require(after.profile().name().isEmpty() || normalized(after.profile().name()), "Invalid profile name.");
        if (!before.profile().name().isEmpty()) {
            require(!after.profile().name().isEmpty(), "Profile name cannot be cleared.");
        }
        timezone(after.profile().timezone());
        Map<String, Project> projects = index(after.projects(), Project::id);
        Map<String, Classification> classes = index(after.classifications(), Classification::id);
        Map<String, Note> notes = index(after.notes(), Note::id);
        Map<String, Discussion> discussions = index(after.discussions(), Discussion::id);
        Map<String, Task> tasks = index(after.tasks(), Task::id);
        Set<String> identities = new HashSet<>();
        for (Project project : after.projects()) {
            workspace(project.workspace());
            if (project.id().equals(project.workspace() + "-default")) {
                require(project.defaultProject() && !project.archived(), "Default projects must remain active.");
            } else {
                uuid(project.id());
                require(!project.defaultProject(), "Only server-owned projects can be defaults.");
            }
            unique(identities, project.id());
            name(project.name(), 120, "Project name");
            bounded(project.description(), 8000, "Project description");
        }
        for (String workspace : WORKSPACES) {
            Project project = projects.get(workspace + "-default");
            require(project != null && workspace.equals(project.workspace()), "A default project is required in each space.");
        }
        Set<String> names = new HashSet<>();
        for (Classification item : after.classifications()) {
            identity(identities, item.id());
            workspace(item.workspace());
            require(item.kind() != null && Set.of("category", "tag").contains(item.kind()), "Invalid classification kind.");
            name(item.name(), 80, "Classification name");
            unique(names, item.workspace() + ":" + item.kind() + ":" + item.name().toLowerCase(Locale.FRENCH));
        }
        // Historical references retain ownership even after a classification was removed.
        for (Note note : before.notes()) {
            for (Revision revision : note.revisions()) {
                historicalClass(classes, revision.category(), note.workspace(), "category");
                for (String tag : revision.tags()) {
                    historicalClass(classes, tag, note.workspace(), "tag");
                }
            }
        }
        Set<String> blockIdentities = new HashSet<>();
        for (Note note : after.notes()) {
            identity(identities, note.id());
            project(projects, note.project(), note.workspace());
            revision(note.snapshot());
            classificationReferences(classes, note.workspace(), note.category(), note.tags());
            list(note.revisions(), 1000, "Revisions");
            require(note.version() == note.revisions().size(), "Revision numbers must be contiguous.");
            for (int i = 0; i < note.revisions().size(); i++) {
                Revision revision = note.revisions().get(i);
                revision(revision);
                require(revision.version() == i + 1, "Revision numbers must be contiguous.");
                if (i > 0) {
                    require(!Instant.parse(revision.updatedAt()).isBefore(
                            Instant.parse(note.revisions().get(i - 1).updatedAt())), "Revision dates must be ordered.");
                }
            }
            Revision latest = note.revisions().getLast();
            require(sameContentExceptClassification(note.snapshot(), latest), "The current note must match its latest revision.");
            require(note.category().equals(latest.category()) || note.category().isEmpty()
                    && !classes.containsKey(latest.category()), "Current category cannot rewrite a revision.");
            require(note.tags().equals(latest.tags().stream().filter(classes::containsKey).toList()),
                    "Current tags must match the latest revision, minus removed classifications.");
            for (Block block : note.blocks()) {
                unique(blockIdentities, block.id());
            }
        }
        Set<String> messageIdentities = new HashSet<>();
        for (Discussion discussion : after.discussions()) {
            identity(identities, discussion.id());
            project(projects, discussion.project(), discussion.workspace());
            name(discussion.title(), 200, "Discussion title");
            bounded(discussion.subject(), 8000, "Discussion subject");
            list(discussion.messages(), ENTITY_LIMIT, "Messages");
            Instant previous = Instant.MIN;
            for (AssistantState.Message message : discussion.messages()) {
                uuid(message.id());
                unique(messageIdentities, message.id());
                require(message.text() != null && !message.text().isBlank(), "A message cannot be empty.");
                bounded(message.text(), 8000, "Message");
                timestamp(message.createdAt());
                Instant instant = Instant.parse(message.createdAt());
                require(!instant.isBefore(previous), "Messages must be ordered.");
                previous = instant;
            }
        }
        for (Task task : after.tasks()) {
            identity(identities, task.id());
            Project project = project(projects, task.project(), task.workspace());
            name(task.name(), 200, "Task name");
            name(task.instructions(), 8000, "Task instructions");
            require(task.recurrence() != null && Set.of("manual", "daily", "weekly").contains(task.recurrence()),
                    "Invalid recurrence.");
            require(task.time() != null && task.time().matches("(?:[01][0-9]|2[0-3]):[0-5][0-9]"), "Invalid local time.");
            require(task.weekday() != null && task.weekday().matches("[1-7]"), "Weekday must be 1 through 7.");
            timezone(task.timezone());
            require(!project.archived() || task.paused(), "Tasks in archived projects must be paused.");
        }
        // Content IDs cannot impersonate another type of resource, even in a different space.
        for (String id : blockIdentities) {
            unique(identities, id);
        }
        for (String id : messageIdentities) {
            unique(identities, id);
        }
        transitions(before, after, projects, classes, notes, discussions, tasks);
    }

    private void transitions(AssistantState before, AssistantState after, Map<String, Project> projects,
            Map<String, Classification> classes, Map<String, Note> notes,
            Map<String, Discussion> discussions, Map<String, Task> tasks) {
        Map<String, Project> oldProjects = index(before.projects(), Project::id);
        Map<String, Note> oldNotes = index(before.notes(), Note::id);
        Map<String, Discussion> oldDiscussions = index(before.discussions(), Discussion::id);
        Map<String, Task> oldTasks = index(before.tasks(), Task::id);
        Map<String, Classification> oldClasses = index(before.classifications(), Classification::id);
        Map<String, String> oldOwners = owners(before);
        Map<String, String> newOwners = owners(after);
        for (Map.Entry<String, String> entry : oldOwners.entrySet()) {
            String newOwner = newOwners.get(entry.getKey());
            invariant(newOwner == null || newOwner.equals(entry.getValue()), "Identity type and workspace are immutable.");
        }
        for (Project old : before.projects()) {
            Project current = projects.get(old.id());
            invariant(current != null, "Projects cannot be hard-deleted.");
            invariant(old.defaultProject() == current.defaultProject(), "Default project identity is server-owned.");
            if (old.archived()) {
                invariant(old.name().equals(current.name()) && old.description().equals(current.description()),
                        "An archived project is read-only; unarchive it before editing.");
            }
        }
        for (Project current : after.projects()) {
            if (!oldProjects.containsKey(current.id())) {
                invariant(!current.archived(), "A new project must be active.");
            }
        }
        for (Classification old : before.classifications()) {
            Classification current = classes.get(old.id());
            invariant(current == null || old.kind().equals(current.kind()), "Classification kind is immutable.");
        }
        for (Note old : before.notes()) {
            Note current = notes.get(old.id());
            invariant(current != null, "Notes must go through trash, not hard deletion.");
            invariant(current.revisions().size() >= old.revisions().size()
                    && current.revisions().subList(0, old.revisions().size()).equals(old.revisions()),
                    "Revision history is append-only.");
            if (current.version() == old.version()) {
                invariant(current.revisions().equals(old.revisions())
                        && sameContentExceptClassification(current.snapshot(), old.snapshot())
                        && current.project().equals(old.project()), "An edit must append a revision.");
                invariant(current.category().equals(old.category()) || current.category().isEmpty()
                        && !classes.containsKey(old.category()), "A category edit must append a revision.");
                invariant(current.tags().equals(old.tags().stream().filter(classes::containsKey).toList()),
                        "A tag edit must append a revision.");
            } else {
                invariant(current.version() == old.version() + 1, "An edit must append exactly one revision.");
                invariant(!old.deleted() && !current.deleted(), "Restore a deleted note before editing.");
                invariant(current.snapshot().equals(current.revisions().getLast()), "An edit must match the appended revision.");
                invariant(!Instant.parse(current.updatedAt()).isBefore(Instant.parse(old.updatedAt())),
                        "Revision dates must be ordered.");
            }
            if (!current.equals(old)) {
                boolean classificationCleanup = current.deleted() == old.deleted()
                        && current.version() == old.version() && current.project().equals(old.project());
                if (!classificationCleanup) {
                    writable(oldProjects, old.project(), old.workspace());
                    // Archiving in the same atomic write cannot hide edits to child resources.
                    writable(projects, current.project(), current.workspace());
                }
            }
        }
        for (Note current : after.notes()) {
            if (!oldNotes.containsKey(current.id())) {
                invariant(current.version() == 1 && !current.deleted(), "New notes must start active at revision 1.");
                invariant(current.snapshot().equals(current.revisions().getFirst()), "New note snapshot must match revision 1.");
                writable(projects, current.project(), current.workspace());
            }
        }
        for (Discussion old : before.discussions()) {
            Discussion current = discussions.get(old.id());
            invariant(current != null, "Discussions cannot be hard-deleted.");
            invariant(current.project().equals(old.project()), "A discussion cannot change project.");
            invariant(current.messages().size() >= old.messages().size()
                    && current.messages().subList(0, old.messages().size()).equals(old.messages()),
                    "Message history is append-only.");
            if (!current.equals(old)) {
                writable(oldProjects, old.project(), old.workspace());
                writable(projects, current.project(), current.workspace());
            }
        }
        for (Discussion current : after.discussions()) {
            if (!oldDiscussions.containsKey(current.id())) {
                writable(projects, current.project(), current.workspace());
            }
        }
        for (Task old : before.tasks()) {
            Task current = tasks.get(old.id());
            invariant(current != null, "Tasks cannot be hard-deleted.");
            Project oldProject = oldProjects.get(old.project());
            Project newProject = projects.get(current.project());
            if (!current.equals(old) && (oldProject.archived() || newProject.archived())) {
                Task paused = new Task(old.id(), old.workspace(), old.project(), old.name(), old.instructions(),
                        old.recurrence(), old.time(), old.weekday(), old.timezone(), true);
                invariant(!oldProject.archived() && newProject.archived() && current.equals(paused),
                        "Archived project tasks are read-only except automatic suspension.");
            }
            if (oldProject.archived() && !projects.get(old.project()).archived()) {
                invariant(current.paused(), "Unarchiving a project does not resume its tasks.");
            }
        }
        for (Task current : after.tasks()) {
            if (!oldTasks.containsKey(current.id())) {
                writable(projects, current.project(), current.workspace());
            }
        }
        // A removed classification may not have its identity reused as another resource type.
        for (Classification old : oldClasses.values()) {
            invariant(!newOwners.containsKey(old.id()) || newOwners.get(old.id()).equals("classification:" + old.workspace()),
                    "Classification identities cannot change type.");
        }
    }

    private static Map<String, String> owners(AssistantState state) {
        Map<String, String> result = new HashMap<>();
        state.projects().forEach(p -> owner(result, p.id(), "project:" + p.workspace()));
        state.notes().forEach(n -> {
            owner(result, n.id(), "note:" + n.workspace());
            n.revisions().forEach(r -> r.blocks().forEach(b -> owner(result, b.id(), "block:" + n.workspace() + ":" + n.id())));
        });
        state.classifications().forEach(c -> owner(result, c.id(), "classification:" + c.workspace()));
        state.discussions().forEach(d -> {
            owner(result, d.id(), "discussion:" + d.workspace());
            d.messages().forEach(m -> owner(result, m.id(), "message:" + d.workspace() + ":" + d.id()));
        });
        state.tasks().forEach(t -> owner(result, t.id(), "task:" + t.workspace()));
        return result;
    }

    private static void owner(Map<String, String> owners, String id, String owner) {
        String previous = owners.putIfAbsent(id, owner);
        invariant(previous == null || previous.equals(owner), "Historical identities cannot change type, space or parent.");
    }

    private static void historicalClass(Map<String, Classification> classes, String id, String workspace, String kind) {
        Classification current = classes.get(id);
        invariant(current == null || current.workspace().equals(workspace) && current.kind().equals(kind),
                "Historical classification identity cannot change space or kind.");
    }

    private static void revision(Revision revision) {
        require(revision != null && revision.version() > 0, "A revision is required.");
        name(revision.title(), 200, "Note title");
        timestamp(revision.updatedAt());
        list(revision.blocks(), 500, "Blocks");
        require(!revision.blocks().isEmpty(), "A note requires content.");
        int length = 0;
        boolean content = false;
        Set<String> blocks = new HashSet<>();
        for (Block block : revision.blocks()) {
            require(block != null, "Block is required.");
            uuid(block.id());
            unique(blocks, block.id());
            require(block.type() != null && BLOCK_TYPES.contains(block.type()), "Invalid block type.");
            bounded(block.text(), 100_000, "Block text");
            length += block.text().length();
            content |= !block.text().isBlank();
            require(block.checked() == null || block.type().equals("checklist"), "Only checklist blocks may be checked.");
            if (Set.of("link", "image", "video").contains(block.type())) {
                safeUrl(block.text());
            }
        }
        require(content && length <= 100_000, "Note content must contain 1 to 100,000 characters.");
        require(revision.category() != null, "Category must be a UUID or an empty string.");
        if (!revision.category().isEmpty()) {
            uuid(revision.category());
        }
        list(revision.tags(), 50, "Tags");
        Set<String> tags = new HashSet<>();
        for (String tag : revision.tags()) {
            uuid(tag);
            unique(tags, tag);
        }
    }

    private static boolean sameContentExceptClassification(Revision left, Revision right) {
        return left.version() == right.version() && left.title().equals(right.title())
                && left.blocks().equals(right.blocks()) && left.updatedAt().equals(right.updatedAt());
    }

    private static void classificationReferences(Map<String, Classification> classes, String workspace,
            String category, List<String> tags) {
        if (!category.isEmpty()) {
            Classification item = classes.get(category);
            require(item != null && item.workspace().equals(workspace) && item.kind().equals("category"),
                    "Category must belong to the note's space.");
        }
        for (String tag : tags) {
            Classification item = classes.get(tag);
            require(item != null && item.workspace().equals(workspace) && item.kind().equals("tag"),
                    "Tags must belong to the note's space.");
        }
    }

    private static Project project(Map<String, Project> projects, String id, String workspace) {
        workspace(workspace);
        Project project = projects.get(id);
        require(project != null && project.workspace().equals(workspace), "Project must belong to the object's space.");
        return project;
    }

    private static void writable(Map<String, Project> projects, String id, String workspace) {
        if (project(projects, id, workspace).archived()) {
            throw new AssistantProblem(409, "PROJECT_ARCHIVED", "The project is archived and read-only.");
        }
    }

    private static <T> Map<String, T> index(List<T> values, Function<T, String> id) {
        list(values, ENTITY_LIMIT, "Entities");
        Map<String, T> result = new HashMap<>();
        for (T value : values) {
            require(value != null, "Entity is required.");
            String key = id.apply(value);
            require(key != null && result.putIfAbsent(key, value) == null, "Entity IDs must be unique.");
        }
        return result;
    }

    private static void list(List<?> values, int max, String label) {
        require(values != null && values.size() <= max && values.stream().noneMatch(Objects::isNull),
                label + " must be a non-null list with at most " + max + " entries.");
    }

    private static void workspace(String value) {
        require(value != null && WORKSPACES.contains(value), "Unknown workspace.");
    }

    private static void identity(Set<String> identities, String value) {
        uuid(value);
        unique(identities, value);
    }

    private static void unique(Set<String> identities, String value) {
        require(identities.add(value), "Identities and normalized names must be unique.");
    }

    private static void uuid(String value) {
        try {
            require(value != null && value.equals(UUID.fromString(value).toString()), "A canonical UUID is required.");
        } catch (IllegalArgumentException exception) {
            throw new AssistantProblem(422, "VALIDATION_FAILED", "A canonical UUID is required.");
        }
    }

    private static void name(String value, int max, String label) {
        bounded(value, max, label);
        require(!value.isBlank() && normalized(value), label + " must be non-empty with normalized whitespace.");
    }

    private static boolean normalized(String value) {
        return value.equals(value.replaceAll("(?U)\\s+", " ").trim());
    }

    private static void bounded(String value, int max, String label) {
        require(value != null && value.length() <= max, label + " must contain at most " + max + " characters.");
    }

    private static void timezone(String value) {
        require(value != null && ZoneId.getAvailableZoneIds().contains(value), "An IANA timezone is required.");
    }

    private static void timestamp(String value) {
        try {
            require(value != null && value.endsWith("Z"), "An ISO UTC timestamp is required.");
            Instant.parse(value);
        } catch (java.time.DateTimeException exception) {
            throw new AssistantProblem(422, "VALIDATION_FAILED", "An ISO UTC timestamp is required.");
        }
    }

    private static void safeUrl(String value) {
        try {
            URI uri = URI.create(value);
            require(("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                    && uri.getHost() != null && uri.getRawUserInfo() == null, "URLs must be HTTP(S) without credentials.");
        } catch (IllegalArgumentException exception) {
            throw new AssistantProblem(422, "VALIDATION_FAILED", "URLs must be HTTP(S) without credentials.");
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssistantProblem(422, "VALIDATION_FAILED", message);
        }
    }

    private static void invariant(boolean condition, String message) {
        if (!condition) {
            throw new AssistantProblem(409, "INVALID_STATE", message);
        }
    }
}
