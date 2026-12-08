package fr.tiogars.domaintemplate.domains.assistant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import fr.tiogars.domaintemplate.api.content.NoteBlocks;
import tools.jackson.databind.ObjectMapper;

class HistoricalImportTest {
    @Test
    void conversionPreservesChecklistStateAndLinksWithoutLoadingAnything() {
        var source = List.of(new AssistantState.Block("old", "checklist", "Terminé", true),
                new AssistantState.Block("url", "link", "https://example.invalid/original.pdf", null));
        var converted = HistoricalImport.blocks(source);
        var items = (List<?>) converted.getFirst().get("items");
        assertEquals(true, ((Map<?, ?>) items.getFirst()).get("checked"));
        assertEquals("Terminé", ((Map<?, ?>) items.getFirst()).get("text"));
        assertEquals("https://example.invalid/original.pdf", converted.getLast().get("url"));
        NoteBlocks.validate(new ObjectMapper().valueToTree(converted), "blocks");
        assertEquals(converted, HistoricalImport.blocks(source));
    }

    @Test
    void previewReportsIncompatibleHistoricalRevisionsEvenWhenCurrentBlocksAreValid() {
        var initial = AssistantState.initial();
        var old = new AssistantState.Revision(1, "Avant",
                List.of(new AssistantState.Block("remote", "image", "https://example.invalid/picture", null)),
                "", List.of(), "2025-01-01T00:00:00Z");
        var note = new AssistantState.Note("n", "personnel", "personnel-default", false, 2, "Après",
                List.of(new AssistantState.Block("text", "text", "Conservé", null)),
                "", List.of(), "2025-01-02T00:00:00Z", List.of(old));
        var source = new AssistantState(initial.profile(), initial.projects(), List.of(note), List.of(), List.of(), List.of());
        var issues = HistoricalImport.incompatibilities(source);
        assertFalse(issues.isEmpty());
        assertTrue(issues.getFirst().contains("révision/1"));
    }
}
