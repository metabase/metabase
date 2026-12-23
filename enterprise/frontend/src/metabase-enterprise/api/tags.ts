import type { TagDescription } from "@reduxjs/toolkit/query";

import type { TagType } from "metabase/api/tags";
import {
  TAG_TYPES,
  invalidateRemoteSyncContentTags,
  provideCollectionTags,
  provideDatabaseTags,
  provideFieldListTags,
  provideTableTags,
  provideUserTags,
} from "metabase/api/tags";
import {
  type ActionDependencyNode,
  type ActionTest,
  type ActionTestDependencyNode,
  type CardDependencyNode,
  type CardTest,
  type CardTestDependencyNode,
  DEPENDENCY_TYPES,
  type DashboardDependencyNode,
  type DataAppDependencyNode,
  type DataTestRun,
  type DependencyGraph,
  type DependencyNode,
  type DocumentDependencyNode,
  type HttpRequestSecret,
  type HttpRequestVariable,
  type MeasureDependencyNode,
  type MeasureTest,
  type MeasureTestDependencyNode,
  type PythonLibrary,
  type SandboxDependencyNode,
  type SegmentDependencyNode,
  type SegmentTest,
  type SegmentTestDependencyNode,
  type Session,
  type SnippetDependencyNode,
  type SourceReplacementRun,
  type SupportAccessGrant,
  type TableDependencyNode,
  type TestFixture,
  type TestFixtureDependencyNode,
  type TestFixtureId,
  type TestSuite,
  type TransformDependencyNode,
  type TransformTest,
  type TransformTestDependencyNode,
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
  "card-test",
  "segment-test",
  "action-test",
  "measure-test",
  "test-fixture",
  "data-test-run",
  "test-suite",
  "test-suite-run",
  "http-action-variable",
  "http-action-secret",
  "http-action-service",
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

export function invalidateEnterpriseRemoteSyncContentTags(): TagDescription<EnterpriseTagType>[] {
  return [
    ...invalidateRemoteSyncContentTags(),
    tag("transform-job"),
    tag("python-transform-library"),
  ];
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

function provideSavedTestDependencyNodeTags(
  node:
    | TransformTestDependencyNode
    | CardTestDependencyNode
    | SegmentTestDependencyNode
    | MeasureTestDependencyNode
    | ActionTestDependencyNode,
): TagDescription<EnterpriseTagType>[] {
  return [
    idTag(node.type, node.id),
    ...(node.data.creator != null ? provideUserTags(node.data.creator) : []),
  ];
}

function provideTestFixtureDependencyNodeTags(
  node: TestFixtureDependencyNode,
): TagDescription<EnterpriseTagType>[] {
  return [
    idTag("test-fixture", node.id),
    ...(node.data.creator != null ? provideUserTags(node.data.creator) : []),
  ];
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
    case "transform-test":
    case "card-test":
    case "segment-test":
    case "measure-test":
    case "action-test":
      return provideSavedTestDependencyNodeTags(node);
    case "test-fixture":
      return provideTestFixtureDependencyNodeTags(node);
    case "http-action-secret":
    case "http-action-variable":
    case "http-action-service":
      return [idTag(node.type, node.id)];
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
  return [idTag("transform-test", test.id), ...provideDataTestDatabaseTags()];
}

// `database_refusal` and `can_run` depend on how the test's database is configured
function provideDataTestDatabaseTags(): TagDescription<EnterpriseTagType>[] {
  return [listTag("database")];
}

export function provideTransformTestListTags(
  tests: TransformTest[],
): TagDescription<EnterpriseTagType>[] {
  return [
    listTag("transform-test"),
    ...tests.flatMap(provideTransformTestTags),
  ];
}

export function provideCardTestTags(
  test: CardTest,
): TagDescription<EnterpriseTagType>[] {
  return [
    idTag("card-test", test.id),
    idTag("card", test.card_id),
    ...provideDataTestDatabaseTags(),
  ];
}

export function provideCardTestListTags(
  tests: CardTest[],
): TagDescription<EnterpriseTagType>[] {
  return [listTag("card-test"), ...tests.flatMap(provideCardTestTags)];
}

export function provideSegmentTestTags(
  test: SegmentTest,
): TagDescription<EnterpriseTagType>[] {
  return [
    idTag("segment-test", test.id),
    idTag("segment", test.segment_id),
    ...provideDataTestDatabaseTags(),
  ];
}

export function provideSegmentTestListTags(
  tests: SegmentTest[],
): TagDescription<EnterpriseTagType>[] {
  return [listTag("segment-test"), ...tests.flatMap(provideSegmentTestTags)];
}

export function provideActionTestTags(
  test: ActionTest,
): TagDescription<EnterpriseTagType>[] {
  return [
    idTag("action-test", test.id),
    idTag("action", test.action_id),
    ...provideDataTestDatabaseTags(),
  ];
}

export function provideActionTestListTags(
  tests: ActionTest[],
): TagDescription<EnterpriseTagType>[] {
  return [listTag("action-test"), ...tests.flatMap(provideActionTestTags)];
}

export function provideMeasureTestTags(
  test: MeasureTest,
): TagDescription<EnterpriseTagType>[] {
  return [
    idTag("measure-test", test.id),
    idTag("measure", test.measure_id),
    ...provideDataTestDatabaseTags(),
  ];
}

export function provideMeasureTestListTags(
  tests: MeasureTest[],
): TagDescription<EnterpriseTagType>[] {
  return [listTag("measure-test"), ...tests.flatMap(provideMeasureTestTags)];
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

export function provideTestSuiteTags(
  suite: TestSuite,
): TagDescription<EnterpriseTagType>[] {
  return [idTag("test-suite", suite.id)];
}

export function provideTestSuiteListTags(
  suites: TestSuite[],
): TagDescription<EnterpriseTagType>[] {
  return [listTag("test-suite"), ...suites.flatMap(provideTestSuiteTags)];
}

export function provideTestFixtureTags(
  fixture: TestFixture,
): TagDescription<EnterpriseTagType>[] {
  return [idTag("test-fixture", fixture.id)];
}

export function provideTestFixtureListTags(
  fixtures: TestFixture[],
): TagDescription<EnterpriseTagType>[] {
  return [listTag("test-fixture"), ...fixtures.flatMap(provideTestFixtureTags)];
}

export function provideTestFixtureTestsTags(
  fixtureId: TestFixtureId,
): TagDescription<EnterpriseTagType>[] {
  return [
    idTag("test-fixture", fixtureId),
    listTag("transform-test"),
    listTag("card-test"),
    listTag("segment-test"),
    listTag("action-test"),
    listTag("measure-test"),
  ];
}

/** A name that no stored item has has no id to tag. */
export function provideHttpRequestItemListTags(
  type: "http-action-secret" | "http-action-variable",
  items: (HttpRequestSecret | HttpRequestVariable)[],
): TagDescription<EnterpriseTagType>[] {
  return [
    listTag(type),
    ...items.flatMap((item) => ("id" in item ? [idTag(type, item.id)] : [])),
  ];
}
