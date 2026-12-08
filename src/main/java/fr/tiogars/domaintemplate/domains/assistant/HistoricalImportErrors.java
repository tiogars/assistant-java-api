package fr.tiogars.domaintemplate.domains.assistant;

import org.springframework.web.bind.annotation.RestControllerAdvice;

import fr.tiogars.domaintemplate.api.support.ApiErrors;

@RestControllerAdvice(assignableTypes = {HistoricalImportController.class, ArchivedNotes.class})
public class HistoricalImportErrors extends ApiErrors {
}
