import type { TagDescription } from "@reduxjs/toolkit/query";

import type { TagType } from "metabase/api/tags";
import {
  TAG_TYPES,
  provideCollectionTags,
  provideDatabaseTags,
  provideFieldListTags,
  provideTableTags,
  provideUserTags,
} from "metabase/api/tags";
import {
  type ActionDependencyNode,
  type CardDependencyNode,
  DEPENDENCY_TYPES,
  type DashboardDependencyNode,
  type DataAppDependencyNode,
  type DataTestRun,
  type DependencyGraph,
  type DependencyNode,
  type DocumentDependencyNode,
  type HttpAction,
  type HttpRequestEnv,
  type HttpRequestSecret,
  type MeasureDependencyNode,
  type PythonLibrary,
  type SandboxDependencyNode,
  type SegmentDependencyNode,
  type Session,
  type SnippetDependencyNode,
  type SourceReplacementRun,
  type SupportAccessGrant,
  type TableDependencyNode,
  type TransformDependencyNode,
  type TransformTest,
} from "metabase-types/api";

export const ENTERPRISE_TAG_TYPES = [
  ...TAG_TYPES,
  "custom-viz-plugin",
  "scim",
  "gsheets-status",
  "sandbox",
  "git-tree",
  "git-file-content",
  "remote-sync-branches",
  "source-replacement-run",
  "python-transform-library",
  "support-access-grant",
  "support-access-grant-current",
  "library-collection",
  "ai-controls-permissions",
  "ai-controls-mcp-permissions",
  "ai-controls-usage-instance-limit",
  "ai-controls-usage-group-limits",
  "ai-controls-usage-tenant-limits",
  "data-complexity-scores",
  "security-advisory",
  "security-health-check",
  "session",
  "transform-test",
  "data-test-run",
  "http-request-env",
  "http-request-secret",
] as const;

export type EnterpriseTagType = TagType | (typeof ENTERPRISE_TAG_TYPES)[number];

export function tag(
  type: EnterpriseTagType,
): TagDescription<EnterpriseTagType> {
  return { type };
}

export function listTag(
  type: EnterpriseTagType,
): TagDescription<EnterpriseTagType> {
  return { type, id: "LIST" };
}

export function idTag(
  type: EnterpriseTagType,
  id: string | number,
): TagDescription<EnterpriseTagType> {
  return { type, id };
}

export function invalidateTags(
  error: unknown,
  tags: TagDescription<EnterpriseTagType>[],
): TagDescription<EnterpriseTagType>[] {
  return !error ? tags : [];
}

export function provideMfaStatusTags(): TagDescription<EnterpriseTagType>[] {
  return [tag("mfa-status")];
}

export function providePythonLibraryTags(
  library: PythonLibrary,
): TagDescription<EnterpriseTagType>[] {
  return [idTag("python-transform-library", library.path)];
}

function provideCardDependencyNodeTags(
  node: CardDependencyNode,
): TagDescription<EnterpriseTagType>[] {
  return [
    idTag("card", node.id),
    ...(node.data.creator != null ? provideUserTags(node.data.creator) : []),
    ...(node.data["last-edit-info"] != null
      ? provideUserTags(node.data["last-edit-info"])
      : []),
    ...(node.data.collection != null
      ? provideCollectionTags(node.data.collection)
      : []),
    ...(node.data.dashboard != null
      ? [idTag("dashboard", node.data.dashboard.id)]
      : []),
  ];
}

function provideTableDependencyNodeTags(
  node: TableDependencyNode,
): TagDescription<EnterpriseTagType>[] {
  return [
    idTag("table", node.id),
    ...(node.data.db != null ? provideDatabaseTags(node.data.db) : []),
    ...(node.data.fields != null ? provideFieldListTags(node.data.fields) : []),
  ];
}

function provideTransformDependencyNodeTags(
  node: TransformDependencyNode,
): TagDescription<EnterpriseTagType>[] {
  return [
    idTag("transform", node.id),
    ...(node.data.table != null ? provideTableTags(node.data.table) : []),
  ];
}

function provideSnippetDependencyNodeTags(
  node: SnippetDependencyNode,
): TagDescription<EnterpriseTagType>[] {
  return [idTag("snippet", node.id)];
}

function provideDashboardDependencyNodeTags(
  node: DashboardDependencyNode,
): TagDescription<EnterpriseTagType>[] {
  return [
    idTag("dashboard", node.id),
    ...(node.data.creator != null ? provideUserTags(node.data.creator) : []),
    ...(node.data["last-edit-info"] != null
      ? provideUserTags(node.data["last-edit-info"])
      : []),
    ...(node.data.collection != null
      ? provideCollectionTags(node.data.collection)
      : []),
  ];
}

function provideDocumentDependencyNodeTags(
  node: DocumentDependencyNode,
): TagDescription<EnterpriseTagType>[] {
  return [
    idTag("document", node.id),
    ...(node.data.creator != null ? provideUserTags(node.data.creator) : []),
    ...(node.data.collection != null
      ? provideCollectionTags(node.data.collection)
      : []),
  ];
}

function provideSandboxDependencyNodeTags(
  node: SandboxDependencyNode,
): TagDescription<EnterpriseTagType>[] {
  return [
    idTag("sandbox", node.id),
    ...(node.data.table ? provideTableTags(node.data.table) : []),
  ];
}

function provideSegmentDependencyNodeTags(
  node: SegmentDependencyNode,
): TagDescription<EnterpriseTagType>[] {
  return [
    idTag("segment", node.id),
    ...(node.data.creator != null ? provideUserTags(node.data.creator) : []),
    ...(node.data.table ? provideTableTags(node.data.table) : []),
  ];
}

function provideMeasureDependencyNodeTags(
  node: MeasureDependencyNode,
): TagDescription<EnterpriseTagType>[] {
  return [
    idTag("measure", node.id),
    ...(node.data.creator != null ? provideUserTags(node.data.creator) : []),
    ...(node.data.table ? provideTableTags(node.data.table) : []),
  ];
}

function provideActionDependencyNodeTags(
  node: ActionDependencyNode,
): TagDescription<EnterpriseTagType>[] {
  return [
    idTag("action", node.id),
    ...(node.data.creator != null ? provideUserTags(node.data.creator) : []),
    ...(node.data.collection != null
      ? provideCollectionTags(node.data.collection)
      : []),
  ];
}

function provideDataAppDependencyNodeTags(
  node: DataAppDependencyNode,
): TagDescription<EnterpriseTagType>[] {
  // the data app endpoints tag apps by their slug, not their id
  return [idTag("data-app", node.data.name)];
}

export function provideDependencyNodeTags(
  node: DependencyNode,
): TagDescription<EnterpriseTagType>[] {
  switch (node.type) {
    case "card":
      return provideCardDependencyNodeTags(node);
    case "table":
      return provideTableDependencyNodeTags(node);
    case "transform":
      return provideTransformDependencyNodeTags(node);
    case "snippet":
      return provideSnippetDependencyNodeTags(node);
    case "dashboard":
      return provideDashboardDependencyNodeTags(node);
    case "document":
      return provideDocumentDependencyNodeTags(node);
    case "sandbox":
      return provideSandboxDependencyNodeTags(node);
    case "segment":
      return provideSegmentDependencyNodeTags(node);
    case "measure":
      return provideMeasureDependencyNodeTags(node);
    case "action":
      return provideActionDependencyNodeTags(node);
    case "data-app":
      return provideDataAppDependencyNodeTags(node);
  }
}

export function provideDependencyNodeListTags(nodes: DependencyNode[]) {
  return [
    ...DEPENDENCY_TYPES.map(listTag),
    ...nodes.flatMap(provideDependencyNodeTags),
  ];
}

export function provideDependencyGraphTags(
  graph: DependencyGraph,
): TagDescription<EnterpriseTagType>[] {
  return provideDependencyNodeListTags(graph.nodes);
}

export function provideSupportAccessGrantTags(
  grant: SupportAccessGrant,
): TagDescription<EnterpriseTagType>[] {
  return [idTag("support-access-grant", grant.id)];
}

export function provideSupportAccessGrantListTags(
  grants: SupportAccessGrant[],
): TagDescription<EnterpriseTagType>[] {
  return [
    listTag("support-access-grant"),
    ...grants.flatMap(provideSupportAccessGrantTags),
  ];
}

export function provideSessionTags(
  session: Session,
): TagDescription<EnterpriseTagType>[] {
  return [idTag("session", session.id), ...provideUserTags(session.user)];
}

export function provideSessionListTags(
  sessions: Session[],
): TagDescription<EnterpriseTagType>[] {
  return [listTag("session"), ...sessions.flatMap(provideSessionTags)];
}

export function provideSourceReplacementRunTags(
  run: SourceReplacementRun,
): TagDescription<EnterpriseTagType>[] {
  return [idTag("source-replacement-run", run.id)];
}

export function provideSourceReplacementRunListTags(
  runs: SourceReplacementRun[],
): TagDescription<EnterpriseTagType>[] {
  return [
    listTag("source-replacement-run"),
    ...runs.flatMap(provideSourceReplacementRunTags),
  ];
}

export function provideTransformTestTags(
  test: TransformTest,
): TagDescription<EnterpriseTagType>[] {
  return [idTag("transform-test", test.id)];
}

export function provideTransformTestListTags(
  tests: TransformTest[],
): TagDescription<EnterpriseTagType>[] {
  return [
    listTag("transform-test"),
    ...tests.flatMap(provideTransformTestTags),
  ];
}

export function provideDataTestRunTags(
  run: DataTestRun,
): TagDescription<EnterpriseTagType>[] {
  return [idTag("data-test-run", run.id)];
}

export function provideDataTestRunListTags(
  runs: DataTestRun[],
): TagDescription<EnterpriseTagType>[] {
  return [listTag("data-test-run"), ...runs.flatMap(provideDataTestRunTags)];
}

export function provideHttpActionListTags(
  actions: HttpAction[],
): TagDescription<EnterpriseTagType>[] {
  return [listTag("action"), ...actions.flatMap(provideHttpActionTags)];
}

export function provideHttpActionTags(
  action: HttpAction,
): TagDescription<EnterpriseTagType>[] {
  return [idTag("action", action.id)];
}

export function provideHttpRequestEnvListTags(
  envs: HttpRequestEnv[],
): TagDescription<EnterpriseTagType>[] {
  return [
    listTag("http-request-env"),
    ...envs.flatMap(provideHttpRequestEnvTags),
  ];
}

/** A name that actions use and that isn't set has no id to tag. */
export function provideHttpRequestEnvTags(
  env: HttpRequestEnv,
): TagDescription<EnterpriseTagType>[] {
  return env.set ? [idTag("http-request-env", env.id)] : [];
}

export function provideHttpRequestSecretListTags(
  secrets: HttpRequestSecret[],
): TagDescription<EnterpriseTagType>[] {
  return [
    listTag("http-request-secret"),
    ...secrets.flatMap(provideHttpRequestSecretTags),
  ];
}

/** A name that actions use and that isn't set has no id to tag. */
export function provideHttpRequestSecretTags(
  secret: HttpRequestSecret,
): TagDescription<EnterpriseTagType>[] {
  return secret.set ? [idTag("http-request-secret", secret.id)] : [];
}
