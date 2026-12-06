/**
 * Durable contract for the current, single-account Assistant UX.
 *
 * <p>GET /api/v1/assistant/state returns {state,version} and a strong ETag containing a
 * quoted decimal aggregate version (initially "0"). PUT accepts the complete frontend State,
 * requires that exact If-Match, and atomically returns {state,version} with its new ETag.
 * Unchanged PUTs retain the version. An absent precondition is 428, a stale one 412, malformed
 * JSON/unknown properties 400, invalid domain values 422, forbidden lifecycle changes 409,
 * and payloads exceeding 8 MiB UTF-8 413. Errors are application/problem+json with code.
 *
 * <p>The authenticated deployment account owns the fixed personnel and societe workspaces.
 * These aliases and their personnel-default/societe-default project IDs are compatibility
 * exceptions; all other resource, block and message identities must be canonical UUIDs.
 * Workspace assignments, default project flags, revision history and message prefixes are
 * server-validated, never authorization supplied by a client. No resource can move between
 * spaces or be hard-deleted through this endpoint. Classifications alone may be removed,
 * which requires removing their current note references, without rewriting history.
 *
 * <p>New notes start at revision 1 and edits/restorations append exactly one immutable
 * revision. Trash/restore and removal of classification references do not append a revision.
 * Archived projects are read-only and their tasks must be paused; unarchive does not resume
 * tasks. A deleted note must be restored before editing. Lists are capped at 10,000 entities,
 * histories at 1,000 revisions and conversations at 10,000 messages, additionally bounded by
 * the aggregate payload limit. Local drafts remain local and must survive unsuccessful PUTs.
 *
 * <p>Storage is PostgreSQL table assistant_state (id uuid primary key, version bigint not null,
 * payload jsonb not null), with Hibernate optimistic locking and transactional initialization.
 * This adapter does not implement the larger design's resource routes, workspace membership,
 * OIDC, AI execution, file fetching/uploads, scheduled jobs or timed trash purges.
 */
package fr.tiogars.domaintemplate.domains.assistant;
