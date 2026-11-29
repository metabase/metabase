import fetchMock from "fetch-mock";

import type {
  ConformanceDeclaration,
  ConformanceDeclarationId,
  ConformanceDeclarationPreview,
  ConformanceGroup,
  ConformanceGroupDetails,
  ConformanceGroupId,
  DatabaseId,
  ListDatabaseConformanceGroupsResponse,
  PreviewConformanceDeclarationRequest,
} from "metabase-types/api";

export function setupListDatabaseConformanceGroupsEndpoint(
  databaseId: DatabaseId,
  response: ListDatabaseConformanceGroupsResponse,
) {
  fetchMock.get(
    `path:/api/ee/conformance-sync/database/${databaseId}/groups`,
    response,
    { name: `conformance-groups-${databaseId}` },
  );
}

export function setupConformanceGroupEndpoint(group: ConformanceGroupDetails) {
  fetchMock.get(`path:/api/ee/conformance-sync/group/${group.id}`, group, {
    name: `conformance-group-${group.id}`,
  });
}

export function setupUpdateConformanceCloseRuleEndpoint(
  groupId: ConformanceGroupId,
  response: ConformanceGroup | { status: number; body?: unknown },
) {
  fetchMock.put(
    `path:/api/ee/conformance-sync/group/${groupId}/close-rule`,
    response,
    { name: `conformance-close-rule-${groupId}` },
  );
}

type MockErrorResponse = { status: number; body?: unknown };

export function setupListConformanceDeclarationsEndpoint(
  databaseId: DatabaseId,
  declarations: ConformanceDeclaration[],
) {
  fetchMock.get({
    url: "path:/api/ee/conformance-sync/declaration",
    query: { "db-id": databaseId },
    response: declarations,
    name: `conformance-declarations-${databaseId}`,
  });
}

export function setupConformanceDeclarationEndpoint(
  declaration: ConformanceDeclaration,
) {
  fetchMock.get(
    `path:/api/ee/conformance-sync/declaration/${declaration.id}`,
    declaration,
    { name: `conformance-declaration-${declaration.id}` },
  );
}

/** `response` can be a function of the request body, to answer each preview call by its members and pattern. */
export function setupPreviewConformanceDeclarationEndpoint(
  response:
    | ConformanceDeclarationPreview
    | ((
        body: PreviewConformanceDeclarationRequest,
      ) => ConformanceDeclarationPreview),
) {
  fetchMock.post(
    "path:/api/ee/conformance-sync/declaration/preview",
    (call) => {
      if (typeof response !== "function") {
        return response;
      }
      const body: unknown = JSON.parse(String(call.options.body));
      // the form sends this body; the mock trusts it
      return response(body as PreviewConformanceDeclarationRequest);
    },
    { name: "conformance-declaration-preview" },
  );
}

export function setupCreateConformanceDeclarationEndpoint(
  response: ConformanceDeclaration | MockErrorResponse,
) {
  fetchMock.post("path:/api/ee/conformance-sync/declaration", response, {
    name: "conformance-declaration-create",
  });
}

export function setupUpdateConformanceDeclarationEndpoint(
  declarationId: ConformanceDeclarationId,
  response: ConformanceDeclaration | MockErrorResponse,
) {
  fetchMock.put(
    `path:/api/ee/conformance-sync/declaration/${declarationId}`,
    response,
    { name: `conformance-declaration-update-${declarationId}` },
  );
}

export function setupDeleteConformanceDeclarationEndpoint(
  declarationId: ConformanceDeclarationId,
) {
  fetchMock.delete(
    `path:/api/ee/conformance-sync/declaration/${declarationId}`,
    { status: 204 },
    { name: `conformance-declaration-delete-${declarationId}` },
  );
}
