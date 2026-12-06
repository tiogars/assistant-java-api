package fr.tiogars.domaintemplate.domains.auth.models;

/** Current identity and the synchronizer token required for unsafe requests. */
public record SessionIdentity(String username, String csrf_token) {
}
