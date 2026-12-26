import type {
  ActionTestId,
  CardId,
  CardTestId,
  CollectionId,
  DatabaseId,
  ErdParams,
  FieldId,
  MeasureId,
  NativeQuerySnippetId,
  SchemaName,
  SegmentId,
  TableId,
  TestFixtureId,
  TestSuiteId,
  TestSuiteRunId,
  WritebackActionId,
} from "metabase-types/api";

import {
  type DataTestRunListParams,
  dataTestRun,
  dataTestRuns,
} from "./data-testing";
import { appendNameSlug } from "./utils";

const ROOT_URL = "/data-studio";

type OptionalParams = {
  collectionId?: CollectionId;
};

function getQueryString({ collectionId }: OptionalParams) {
  const searchParams = new URLSearchParams();
  if (collectionId != null) {
    searchParams.set("collectionId", String(collectionId));
  }
  const queryString = searchParams.toString();
  return queryString.length > 0 ? `?${queryString}` : "";
}

export const DATA_STUDIO_TABLE_METADATA_TABS = [
  "details",
  "field",
  "segments",
  "measures",
] as const;
export type DataStudioTableMetadataTab =
  (typeof DATA_STUDIO_TABLE_METADATA_TABS)[number];

export function isDataStudioTableMetadataTab(
  tab: unknown,
): tab is DataStudioTableMetadataTab {
  return DATA_STUDIO_TABLE_METADATA_TABS.includes(
    // Unjustified type cast. FIXME
    tab as DataStudioTableMetadataTab,
  );
}

type DataStudioDataParams = {
  databaseId?: DatabaseId;
  schemaName?: SchemaName | null;
  tableId?: TableId;
  tab?: DataStudioTableMetadataTab;
  fieldId?: FieldId;
};

export function dataStudio() {
  return ROOT_URL;
}

export function dataStudioGuide() {
  return `${ROOT_URL}/guide`;
}

export function dataStudioData({
  databaseId,
  schemaName,
  tableId,
  tab,
  fieldId,
}: DataStudioDataParams = {}) {
  const parts = [ROOT_URL, "data"];

  if (databaseId != null) {
    parts.push("database", String(databaseId));

    if (schemaName != null) {
      const schemaId = `${databaseId}:${encodeURIComponent(schemaName)}`;
      parts.push("schema", schemaId);

      if (tableId != null) {
        parts.push("table", String(tableId));

        if (tab != null) {
          parts.push(tab);

          if (fieldId != null && tab === "field") {
            parts.push(String(fieldId));
          }
        }
      }
    }
  }

  return parts.join("/");
}

type ExpandedIdsParams = { expandedIds?: CollectionId[] };

function getExpandedIdsQueryString({ expandedIds }: ExpandedIdsParams) {
  if (!expandedIds?.length) {
    return "";
  }
  const params = new URLSearchParams();
  expandedIds.forEach((id) => params.append("expandedId", String(id)));
  return `?${params.toString()}`;
}

export function dataStudioLibrary(params: ExpandedIdsParams = {}) {
  return `${ROOT_URL}/library${getExpandedIdsQueryString(params)}`;
}

export function dataStudioSnippets(params: ExpandedIdsParams = {}) {
  return `${ROOT_URL}/snippets${getExpandedIdsQueryString(params)}`;
}

export function dataStudioActions(params: ExpandedIdsParams = {}) {
  return `${ROOT_URL}/actions${getExpandedIdsQueryString(params)}`;
}

export function dataStudioWorktrees() {
  return `${ROOT_URL}/worktrees`;
}

export function dataStudioTable(tableId: TableId) {
  return `${dataStudioLibrary()}/tables/${tableId}`;
}

export function dataStudioTableFields(tableId: TableId, fieldId?: FieldId) {
  const baseUrl = `${dataStudioLibrary()}/tables/${tableId}/fields`;
  return fieldId != null ? `${baseUrl}/${fieldId}` : baseUrl;
}

export function dataStudioTableDependencies(tableId: TableId) {
  return `${dataStudioTable(tableId)}/dependencies`;
}

export function dataStudioTableSegments(tableId: TableId) {
  return `${dataStudioTable(tableId)}/segments`;
}

export function dataStudioPublishedTableSegmentNew(tableId: TableId) {
  return `${dataStudioTableSegments(tableId)}/new`;
}

export type DataStudioPublishedTableSegmentUrlOpts = {
  id: SegmentId;
  name?: string;
};

export function dataStudioPublishedTableSegment(
  tableId: TableId,
  { id, name }: DataStudioPublishedTableSegmentUrlOpts,
) {
  return `${dataStudioTableSegments(tableId)}/${appendNameSlug(id, name)}`;
}

export type DataStudioPublishedTableSegmentRevisionsUrlOpts = {
  id: SegmentId;
  name?: string;
};

export function dataStudioPublishedTableSegmentRevisions(
  tableId: TableId,
  { id, name }: DataStudioPublishedTableSegmentRevisionsUrlOpts,
) {
  return `${dataStudioPublishedTableSegment(tableId, { id, name })}/revisions`;
}

export type DataStudioPublishedTableSegmentDependenciesUrlOpts = {
  id: SegmentId;
  name?: string;
};

export function dataStudioPublishedTableSegmentDependencies(
  tableId: TableId,
  { id, name }: DataStudioPublishedTableSegmentDependenciesUrlOpts,
) {
  return `${dataStudioPublishedTableSegment(tableId, { id, name })}/dependencies`;
}

export type DataStudioPublishedTableSegmentTestListUrlOpts = {
  id: SegmentId;
  name?: string;
};

export function dataStudioPublishedTableSegmentTestList(
  tableId: TableId,
  { id, name }: DataStudioPublishedTableSegmentTestListUrlOpts,
) {
  return `${dataStudioPublishedTableSegment(tableId, { id, name })}/tests`;
}

type DataModelSegmentParams = {
  databaseId: DatabaseId;
  schemaName: SchemaName;
  tableId: TableId;
  segmentId: SegmentId;
  segmentName?: string;
};

export function dataStudioDataModelSegment({
  databaseId,
  schemaName,
  tableId,
  segmentId,
  segmentName,
}: DataModelSegmentParams) {
  return `${dataStudioData({ databaseId, schemaName, tableId, tab: "segments" })}/${appendNameSlug(segmentId, segmentName)}`;
}

export function dataStudioDataModelSegmentRevisions(
  params: DataModelSegmentParams,
) {
  return `${dataStudioDataModelSegment(params)}/revisions`;
}

export function dataStudioDataModelSegmentDependencies(
  params: DataModelSegmentParams,
) {
  return `${dataStudioDataModelSegment(params)}/dependencies`;
}

export function dataStudioDataModelSegmentTestList(
  params: DataModelSegmentParams,
) {
  return `${dataStudioDataModelSegment(params)}/tests`;
}

export function newDataStudioDataModelSegment({
  databaseId,
  schemaName,
  tableId,
}: Omit<DataModelSegmentParams, "segmentId" | "segmentName">) {
  return `${dataStudioData({ databaseId, schemaName, tableId, tab: "segments" })}/new`;
}

export function dataStudioTableMeasures(tableId: TableId) {
  return `${dataStudioTable(tableId)}/measures`;
}

export function dataStudioPublishedTableMeasureNew(tableId: TableId) {
  return `${dataStudioTableMeasures(tableId)}/new`;
}

export type DataStudioPublishedTableMeasureUrlOpts = {
  id: MeasureId;
  name?: string;
};

export function dataStudioPublishedTableMeasure(
  tableId: TableId,
  { id, name }: DataStudioPublishedTableMeasureUrlOpts,
) {
  return `${dataStudioTableMeasures(tableId)}/${appendNameSlug(id, name)}`;
}

export type DataStudioPublishedTableMeasureDependenciesUrlOpts = {
  id: MeasureId;
  name?: string;
};

export function dataStudioPublishedTableMeasureDependencies(
  tableId: TableId,
  { id, name }: DataStudioPublishedTableMeasureDependenciesUrlOpts,
) {
  return `${dataStudioPublishedTableMeasure(tableId, { id, name })}/dependencies`;
}

type DataModelMeasureParams = {
  databaseId: DatabaseId;
  schemaName: SchemaName;
  tableId: TableId;
  measureId: MeasureId;
  measureName?: string;
};

export function dataStudioDataModelMeasure({
  databaseId,
  schemaName,
  tableId,
  measureId,
  measureName,
}: DataModelMeasureParams) {
  return `${dataStudioData({ databaseId, schemaName, tableId, tab: "measures" })}/${appendNameSlug(measureId, measureName)}`;
}

export function dataStudioDataModelMeasureDependencies(
  params: DataModelMeasureParams,
) {
  return `${dataStudioDataModelMeasure(params)}/dependencies`;
}

export function dataStudioDataModelMeasureRevisions(
  params: DataModelMeasureParams,
) {
  return `${dataStudioDataModelMeasure(params)}/revisions`;
}

export type DataStudioPublishedTableMeasureRevisionsUrlOpts = {
  id: MeasureId;
  name?: string;
};

export function dataStudioPublishedTableMeasureRevisions(
  tableId: TableId,
  { id, name }: DataStudioPublishedTableMeasureRevisionsUrlOpts,
) {
  return `${dataStudioPublishedTableMeasure(tableId, { id, name })}/revisions`;
}

export function newDataStudioDataModelMeasure({
  databaseId,
  schemaName,
  tableId,
}: Omit<DataModelMeasureParams, "measureId" | "measureName">) {
  return `${dataStudioData({ databaseId, schemaName, tableId, tab: "measures" })}/new`;
}

export type NewDataStudioMetricProps = {
  collectionId?: CollectionId;
};

export function newDataStudioMetric(params: NewDataStudioMetricProps = {}) {
  return `${dataStudioLibrary()}/metrics/new${getQueryString(params)}`;
}

export type DataStudioMetricUrlOpts = {
  id: CardId;
  name?: string;
};

export function dataStudioMetric({ id, name }: DataStudioMetricUrlOpts) {
  return `${dataStudioLibrary()}/metrics/${appendNameSlug(id, name)}`;
}

export type DataStudioMetricOverviewUrlOpts = {
  id: CardId;
  name?: string;
};

export function dataStudioMetricOverview({
  id,
  name,
}: DataStudioMetricOverviewUrlOpts) {
  return `${dataStudioMetric({ id, name })}/overview`;
}

export type DataStudioMetricQueryUrlOpts = {
  id: CardId;
  name?: string;
};

export function dataStudioMetricQuery({
  id,
  name,
}: DataStudioMetricQueryUrlOpts) {
  return `${dataStudioMetric({ id, name })}/query`;
}

export type DataStudioMetricDimensionsUrlOpts = {
  id: CardId;
  name?: string;
};

export function dataStudioMetricDimensions({
  id,
  name,
}: DataStudioMetricDimensionsUrlOpts) {
  return `${dataStudioMetric({ id, name })}/dimensions`;
}

export type DataStudioMetricDependenciesUrlOpts = {
  id: CardId;
  name?: string;
};

export function dataStudioMetricDependencies({
  id,
  name,
}: DataStudioMetricDependenciesUrlOpts) {
  return `${dataStudioMetric({ id, name })}/dependencies`;
}

export type DataStudioMetricHistoryUrlOpts = {
  id: CardId;
  name?: string;
};

export function dataStudioMetricHistory({
  id,
  name,
}: DataStudioMetricHistoryUrlOpts) {
  return `${dataStudioMetric({ id, name })}/history`;
}

export type DataStudioMetricTestListUrlOpts = {
  id: CardId;
  name?: string;
};

export function dataStudioMetricTestList({
  id,
  name,
}: DataStudioMetricTestListUrlOpts) {
  return `${dataStudioMetric({ id, name })}/tests`;
}

export type DataStudioMetricTestUrlOpts = {
  id: CardId;
  name?: string;
};

export function dataStudioMetricTest(
  { id, name }: DataStudioMetricTestUrlOpts,
  testId: CardTestId,
) {
  return `${dataStudioMetricTestList({ id, name })}/${testId}`;
}

export type DataStudioMetricTestRunsUrlOpts = {
  id: CardId;
  name?: string;
};

export function dataStudioMetricTestRuns(
  { id, name }: DataStudioMetricTestRunsUrlOpts,
  testId: CardTestId,
  params?: DataTestRunListParams,
) {
  return dataTestRuns(dataStudioMetricTest({ id, name }, testId), params);
}

type DataStudioSchemaViewerParams = {
  databaseId: DatabaseId;
  schema?: SchemaName;
  tableIds?: readonly TableId[];
};

export function getSchemaViewerParams({
  databaseId,
  schema,
  tableIds,
}: DataStudioSchemaViewerParams): ErdParams {
  const params: ErdParams = { "database-id": databaseId };
  if (schema != null) {
    params.schema = schema;
  }
  if (tableIds != null && tableIds.length > 0) {
    params["table-ids"] = [...tableIds];
  }
  return params;
}

export function dataStudioSchemaViewer(args?: DataStudioSchemaViewerParams) {
  const SCHEMA_VIEWER_BASE_URL = `${ROOT_URL}/schema-viewer`;
  if (!args) {
    return SCHEMA_VIEWER_BASE_URL;
  }

  const queryParams = getSchemaViewerParams(args);
  const params = new URLSearchParams();
  params.set("database-id", String(queryParams["database-id"]));
  if (queryParams.schema != null) {
    params.set("schema", queryParams.schema);
  }
  if (queryParams["table-ids"] != null) {
    for (const id of queryParams["table-ids"]) {
      params.append("table-ids", String(id));
    }
  }
  return `${SCHEMA_VIEWER_BASE_URL}?${params.toString()}`;
}

export function dataStudioGlossary() {
  return `${dataStudio()}/glossary`;
}

export function dataStudioTestFixtures() {
  return `${dataStudio()}/test-fixtures`;
}

export type DataStudioTestFixtureUrlOpts = {
  id: TestFixtureId;
  name?: string;
};

export function dataStudioTestFixture({
  id,
  name,
}: DataStudioTestFixtureUrlOpts) {
  return `${dataStudioTestFixtures()}/${appendNameSlug(id, name)}`;
}

export type DataStudioTestFixtureTestsUrlOpts = {
  id: TestFixtureId;
  name?: string;
};

export function dataStudioTestFixtureTests({
  id,
  name,
}: DataStudioTestFixtureTestsUrlOpts) {
  return `${dataStudioTestFixture({ id, name })}/tests`;
}

export function dataStudioGitSync() {
  return `${dataStudio()}/git-sync`;
}

export type DataStudioSnippetUrlOpts = {
  id: NativeQuerySnippetId;
  name?: string;
};

export function dataStudioSnippet({ id, name }: DataStudioSnippetUrlOpts) {
  return `${dataStudioSnippets()}/${appendNameSlug(id, name)}`;
}

export type DataStudioSnippetDependenciesUrlOpts = {
  id: NativeQuerySnippetId;
  name?: string;
};

export function dataStudioSnippetDependencies({
  id,
  name,
}: DataStudioSnippetDependenciesUrlOpts) {
  return `${dataStudioSnippet({ id, name })}/dependencies`;
}

export function newDataStudioSnippet() {
  return `${dataStudioSnippets()}/new`;
}

export function dataStudioArchivedSnippets() {
  return `${dataStudioSnippets()}/archived`;
}

export type DataStudioActionUrlOpts = {
  id: WritebackActionId;
  name?: string;
};

export function dataStudioAction({ id, name }: DataStudioActionUrlOpts) {
  return `${dataStudioActions()}/${appendNameSlug(id, name)}`;
}

export type DataStudioActionEditUrlOpts = {
  id: WritebackActionId;
  name?: string;
};

export function dataStudioActionEdit({
  id,
  name,
}: DataStudioActionEditUrlOpts) {
  return `${dataStudioAction({ id, name })}/edit`;
}

export type DataStudioActionFieldsUrlOpts = {
  id: WritebackActionId;
  name?: string;
};

export function dataStudioActionFields(
  { id, name }: DataStudioActionFieldsUrlOpts,
  fieldId?: string,
) {
  const fieldsUrl = `${dataStudioAction({ id, name })}/fields`;
  return fieldId != null
    ? `${fieldsUrl}/${encodeURIComponent(fieldId)}`
    : fieldsUrl;
}

export type DataStudioActionDependenciesUrlOpts = {
  id: WritebackActionId;
  name?: string;
};

export function dataStudioActionDependencies({
  id,
  name,
}: DataStudioActionDependenciesUrlOpts) {
  return `${dataStudioAction({ id, name })}/dependencies`;
}

export type DataStudioActionRunUrlOpts = {
  id: WritebackActionId;
  name?: string;
};

export function dataStudioActionRun({ id, name }: DataStudioActionRunUrlOpts) {
  return `${dataStudioAction({ id, name })}/run`;
}

export type DataStudioActionSettingsUrlOpts = {
  id: WritebackActionId;
  name?: string;
};

export function dataStudioActionSettings({
  id,
  name,
}: DataStudioActionSettingsUrlOpts) {
  return `${dataStudioAction({ id, name })}/settings`;
}

export type DataStudioActionTestListUrlOpts = {
  id: WritebackActionId;
  name?: string;
};

export function dataStudioActionTestList({
  id,
  name,
}: DataStudioActionTestListUrlOpts) {
  return `${dataStudioAction({ id, name })}/tests`;
}

export type DataStudioActionTestUrlOpts = {
  id: WritebackActionId;
  name?: string;
};

export function dataStudioActionTest(
  { id, name }: DataStudioActionTestUrlOpts,
  testId: ActionTestId,
) {
  return `${dataStudioActionTestList({ id, name })}/${testId}`;
}

export type DataStudioActionTestRunsUrlOpts = {
  id: WritebackActionId;
  name?: string;
};

export function dataStudioActionTestRuns(
  { id, name }: DataStudioActionTestRunsUrlOpts,
  testId: ActionTestId,
  params?: DataTestRunListParams,
) {
  return dataTestRuns(dataStudioActionTest({ id, name }, testId), params);
}

export function newDataStudioAction() {
  return `${dataStudioActions()}/new`;
}

export function newDataStudioImplicitAction(tableId: TableId) {
  return `${newDataStudioAction()}?table=${tableId}`;
}

export type DataStudioMigrateModelActionsParams = {
  actionId?: WritebackActionId;
};

export function dataStudioMigrateModelActions({
  actionId,
}: DataStudioMigrateModelActionsParams = {}) {
  const searchParams = new URLSearchParams();
  if (actionId != null) {
    searchParams.set("action-id", String(actionId));
  }
  const queryString = searchParams.toString();
  const search = queryString.length > 0 ? `?${queryString}` : "";
  return `${dataStudioActions()}/tools/migrate-model-actions${search}`;
}

export function dataStudioArchivedActions() {
  return `${dataStudioActions()}/archived`;
}

export function dataStudioSettings() {
  return `${dataStudio()}/settings`;
}

export function dataStudioTestSuites() {
  return `${ROOT_URL}/test-suites`;
}

export function dataStudioTestSuite(suiteId: TestSuiteId) {
  return `${dataStudioTestSuites()}/${suiteId}`;
}

export function dataStudioTestSuiteRuns(
  suiteId: TestSuiteId,
  params?: Pick<DataTestRunListParams, "page">,
) {
  return dataTestRuns(dataStudioTestSuite(suiteId), params);
}

export function dataStudioTestSuiteRun(
  suiteId: TestSuiteId,
  runId: TestSuiteRunId,
) {
  return dataTestRun(dataStudioTestSuite(suiteId), runId);
}
