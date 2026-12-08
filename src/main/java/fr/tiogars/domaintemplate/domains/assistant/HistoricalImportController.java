package fr.tiogars.domaintemplate.domains.assistant;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import tools.jackson.databind.JsonNode;

@RestController
public class HistoricalImportController {
    private final HistoricalImport service;

    public HistoricalImportController(HistoricalImport service) {
        this.service = service;
    }

    @PostMapping("/api/v1/assistant/imports/preview")
    public Map<String, Object> preview(@RequestBody HistoricalImport.Selection selection) {
        return service.preview(selection);
    }

    @PostMapping("/api/v1/assistant/imports/{id}/confirm")
    public Map<String, Object> confirm(@PathVariable UUID id, @RequestBody HistoricalImport.Confirmation confirmation) {
        return service.confirm(id, confirmation);
    }

    @GetMapping("/api/v1/workspaces/{workspaceId}/historical-preparations")
    public List<JsonNode> preparations(@PathVariable UUID workspaceId) {
        return service.preparations(workspaceId);
    }
}
