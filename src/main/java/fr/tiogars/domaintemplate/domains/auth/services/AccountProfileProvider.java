package fr.tiogars.domaintemplate.domains.auth.services;

import java.util.Map;

/** Optional contributor of account fields (preferences, workspaces, version) to {@code GET /api/v1/me}. */
@FunctionalInterface
public interface AccountProfileProvider {

    /** Profile fields of the authenticated {@code username}; never contains secrets. */
    Map<String, Object> profile(String username);
}
