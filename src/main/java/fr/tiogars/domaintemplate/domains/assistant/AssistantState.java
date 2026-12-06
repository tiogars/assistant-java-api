package fr.tiogars.domaintemplate.domains.assistant;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/** Wire model matching the current Assistant client; identities are not authorization claims. */
public record AssistantState(@JsonProperty(required = true) Profile profile,
        @JsonProperty(required = true) List<Project> projects,
        @JsonProperty(required = true) List<Note> notes,
        @JsonProperty(required = true) List<Classification> classifications,
        @JsonProperty(required = true) List<Discussion> discussions,
        @JsonProperty(required = true) List<Task> tasks) {

    public record Profile(@JsonProperty(required = true) String name,
            @JsonProperty(required = true) String timezone) { }

    public record Project(@JsonProperty(required = true) String id,
            @JsonProperty(required = true) String workspace,
            @JsonProperty(required = true) String name,
            @JsonProperty(required = true) String description,
            @JsonProperty(required = true) boolean archived,
            @JsonProperty(value = "default", required = true) boolean defaultProject) { }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Block(@JsonProperty(required = true) String id,
            @JsonProperty(required = true) String type,
            @JsonProperty(required = true) String text, Boolean checked) { }

    public record Revision(@JsonProperty(required = true) int version,
            @JsonProperty(required = true) String title,
            @JsonProperty(required = true) List<Block> blocks,
            @JsonProperty(required = true) String category,
            @JsonProperty(required = true) List<String> tags,
            @JsonProperty(required = true) String updatedAt) { }

    public record Note(@JsonProperty(required = true) String id,
            @JsonProperty(required = true) String workspace,
            @JsonProperty(required = true) String project,
            @JsonProperty(required = true) boolean deleted,
            @JsonProperty(required = true) int version,
            @JsonProperty(required = true) String title,
            @JsonProperty(required = true) List<Block> blocks,
            @JsonProperty(required = true) String category,
            @JsonProperty(required = true) List<String> tags,
            @JsonProperty(required = true) String updatedAt,
            @JsonProperty(required = true) List<Revision> revisions) {
        public Revision snapshot() {
            return new Revision(version, title, blocks, category, tags, updatedAt);
        }
    }

    public record Classification(@JsonProperty(required = true) String id,
            @JsonProperty(required = true) String workspace,
            @JsonProperty(required = true) String kind,
            @JsonProperty(required = true) String name) { }

    public record Message(@JsonProperty(required = true) String id,
            @JsonProperty(required = true) String text,
            @JsonProperty(required = true) String createdAt) { }

    public record Discussion(@JsonProperty(required = true) String id,
            @JsonProperty(required = true) String workspace,
            @JsonProperty(required = true) String project,
            @JsonProperty(required = true) String title,
            @JsonProperty(required = true) String subject,
            @JsonProperty(required = true) List<Message> messages) { }

    /** A persisted schedule definition, not a promise that a scheduler or AI execution exists. */
    public record Task(@JsonProperty(required = true) String id,
            @JsonProperty(required = true) String workspace,
            @JsonProperty(required = true) String project,
            @JsonProperty(required = true) String name,
            @JsonProperty(required = true) String instructions,
            @JsonProperty(required = true) String recurrence,
            @JsonProperty(required = true) String time,
            @JsonProperty(required = true) String weekday,
            @JsonProperty(required = true) String timezone,
            @JsonProperty(required = true) boolean paused) { }

    public static AssistantState initial() {
        return new AssistantState(new Profile("", "Europe/Paris"),
                List.of(defaultProject("personnel"), defaultProject("societe")),
                List.of(), List.of(), List.of(), List.of());
    }

    private static Project defaultProject(String workspace) {
        return new Project(workspace + "-default", workspace, "Personnel",
                "Les idées du quotidien et les notes à organiser.", false, true);
    }
}
