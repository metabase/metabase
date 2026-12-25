import fetchMock from "fetch-mock";

import type { Revision, RevisionEntityType } from "metabase-types/api";

import type { MockResponse } from "./types";

export function setupRevisionsEndpoints(revisions: Revision[]) {
  fetchMock.get("path:/api/revision", revisions);
}

/**
 * Answers `GET /api/revision` for one entity with `revisions`. A function
 * builds the answer for each request.
 */
export function setupEntityRevisionsEndpoint(
  entity: RevisionEntityType,
  id: number | string,
  revisions: MockResponse<Revision[]>,
) {
  // `path:` ignores the query string, so the entity and id are matched as query
  // parameters. A request for another entity or id stays unmatched.
  fetchMock.get("path:/api/revision", revisions, {
    query: { entity, id: String(id) },
  });
}

export function setupRevertRevisionEndpoint(revision: Revision) {
  fetchMock.post("path:/api/revision/revert", revision);
}

/**
 * Fails reverts with `status`. With `entity` and `id`, fails only the reverts
 * of that entity.
 */
export function setupRevertRevisionErrorEndpoint({
  message,
  status = 500,
  entity,
  id,
}: {
  message: string;
  status?: number;
  entity?: RevisionEntityType;
  id?: number | string;
}) {
  fetchMock.post(
    "path:/api/revision/revert",
    { status, body: { message } },
    entity != null && id != null
      ? { body: { entity, id }, matchPartialBody: true }
      : {},
  );
}

/**
 * Serves an entity's revisions and a revert endpoint that behaves like the real
 * API: a revert of this entity records `revertRevision` at the top of the list, and
 * `onRevert` is where the spec restores the entity's earlier version.
 */
export function setupRevertableRevisionsEndpoints({
  entity,
  id,
  revisions,
  revertRevision,
  onRevert,
}: {
  entity: RevisionEntityType;
  id: number | string;
  revisions: Revision[];
  revertRevision: Revision;
  onRevert: () => void;
}) {
  let current = revisions;
  fetchMock.get("path:/api/revision", () => current, {
    query: { entity, id: String(id) },
  });
  fetchMock.post(
    "path:/api/revision/revert",
    () => {
      current = [revertRevision, ...current];
      onRevert();
      return revertRevision;
    },
    { body: { entity, id }, matchPartialBody: true },
  );
}
