package fr.tiogars.domaintemplate.api.proposals;

import java.util.Map;
import java.util.UUID;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import fr.tiogars.domaintemplate.api.content.NoteStore;
import fr.tiogars.domaintemplate.api.execution.ExecutionWorker;
import fr.tiogars.domaintemplate.api.execution.RetryPolicy;
import fr.tiogars.domaintemplate.api.support.Access;
import fr.tiogars.domaintemplate.api.support.Rows;

/** Retrying a proposal generation targets the current note version and re-checks the AI gate. */
@Component
public class ProposalRetryPolicy implements RetryPolicy {
    private final ProposalService proposals;
    private final NoteStore notes;
    private final Rows rows;

    public ProposalRetryPolicy(ProposalService proposals, NoteStore notes, Rows rows) {
        this.proposals = proposals;
        this.notes = notes;
        this.rows = rows;
    }

    @Override
    public boolean supports(String kind) {
        return ExecutionWorker.NOTE_IMPROVEMENT_KIND.equals(kind);
    }

    @Override
    @Transactional
    public UUID retry(Map<String, Object> previous, Access.Actor actor) {
        UUID workspaceId = (UUID) previous.get("workspace_id");
        UUID noteId = UUID.fromString(rows.json(previous.get("input")).path("note_id").asString(""));
        Map<String, Object> note = notes.load(workspaceId, noteId, false);
        return proposals.enqueue(workspaceId, (UUID) note.get("project_id"), noteId, Rows.number(note.get("version")),
                actor.accountId(), (UUID) previous.get("id"), ((Number) previous.get("attempt")).intValue() + 1);
    }
}
