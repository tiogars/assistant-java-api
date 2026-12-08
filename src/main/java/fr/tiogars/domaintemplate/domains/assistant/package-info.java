/**
 * Legacy global backup and explicit one-way migration into workspace resources.
 *
 * <p>The connected client uses the relational resource API, never this document for chat
 * authorization. POST /api/v1/assistant/imports/preview accepts explicit targets for both legacy
 * aliases and returns a receipt, source version/hash, complete source and blocking incompatibilities.
 * Only the configured deployment administrator may access the global backup for import; target
 * workspaces require current owner membership. POST /api/v1/assistant/imports/{id}/confirm accepts
 * confirmed=true and the preview's sourceVersion/sourceHash. A changed source returns 409; an
 * incompatible conversion returns 422. Confirmation is transactional and durably replayable.
 *
 * <p>Imported projects remain distinct from existing default projects. Archives, trash and immutable
 * note revisions are retained. Historical block UUIDs and retired classification references receive
 * durable mappings. HTTP-only links and remote image/video blocks block import; no external resource
 * is fetched. Checklists retain their checked state. Tasks become suspended manual reminders with
 * disabled schedules and no queued executions. Discussions remain read-only historical preparations,
 * accessible under /api/v1/workspaces/{id}/historical-preparations, not chat conversations/messages.
 *
 * <p>After confirmation, the original public.assistant_state remains intact but PUT returns
 * 409 HISTORY_READ_ONLY; a PostgreSQL trigger also blocks direct legacy writes. There is no reverse
 * synchronization. The remaining aggregate contract below is retained solely for old backups.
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
