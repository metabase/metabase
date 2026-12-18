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
  WritebackActionId,
} from "metabase-types/api";

import { type DataTestRunListParams, dataTestRuns } from "./data-testing";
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

export type DataStudioPublishedTableSegmentOpts = {
  id: SegmentId;
  name?: string;
};

export function dataStudioPublishedTableSegment(
  tableId: TableId,
  { id, name }: DataStudioPublishedTableSegmentOpts,
) {
  return `${dataStudioTableSegments(tableId)}/${appendNameSlug(id, name)}`;
}

export type DataStudioPublishedTableSegmentRevisionsOpts = {
  id: SegmentId;
  name?: string;
};

export function dataStudioPublishedTableSegmentRevisions(
  tableId: TableId,
  { id, name }: DataStudioPublishedTableSegmentRevisionsOpts,
) {
  return `${dataStudioPublishedTableSegment(tableId, { id, name })}/revisions`;
}

export type DataStudioPublishedTableSegmentDependenciesOpts = {
  id: SegmentId;
  name?: string;
};

export function dataStudioPublishedTableSegmentDependencies(
  tableId: TableId,
  { id, name }: DataStudioPublishedTableSegmentDependenciesOpts,
) {
  return `${dataStudioPublishedTableSegment(tableId, { id, name })}/dependencies`;
}

export type DataStudioPublishedTableSegmentTestListOpts = {
  id: SegmentId;
  name?: string;
};

export function dataStudioPublishedTableSegmentTestList(
  tableId: TableId,
  { id, name }: DataStudioPublishedTableSegmentTestListOpts,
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

export type DataStudioPublishedTableMeasureOpts = {
  id: MeasureId;
  name?: string;
};

export function dataStudioPublishedTableMeasure(
  tableId: TableId,
  { id, name }: DataStudioPublishedTableMeasureOpts,
) {
  return `${dataStudioTableMeasures(tableId)}/${appendNameSlug(id, name)}`;
}

export type DataStudioPublishedTableMeasureDependenciesOpts = {
  id: MeasureId;
  name?: string;
};

export function dataStudioPublishedTableMeasureDependencies(
  tableId: TableId,
  { id, name }: DataStudioPublishedTableMeasureDependenciesOpts,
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

export type DataStudioPublishedTableMeasureRevisionsOpts = {
  id: MeasureId;
  name?: string;
};

export function dataStudioPublishedTableMeasureRevisions(
  tableId: TableId,
  { id, name }: DataStudioPublishedTableMeasureRevisionsOpts,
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

export type DataStudioMetricOpts = {
  id: CardId;
  name?: string;
};

export function dataStudioMetric({ id, name }: DataStudioMetricOpts) {
  return `${dataStudioLibrary()}/metrics/${appendNameSlug(id, name)}`;
}

export type DataStudioMetricOverviewOpts = {
  id: CardId;
  name?: string;
};

export function dataStudioMetricOverview({
  id,
  name,
}: DataStudioMetricOverviewOpts) {
  return `${dataStudioMetric({ id, name })}/overview`;
}

export type DataStudioMetricQueryOpts = {
  id: CardId;
  name?: string;
};

export function dataStudioMetricQuery({ id, name }: DataStudioMetricQueryOpts) {
  return `${dataStudioMetric({ id, name })}/query`;
}

export type DataStudioMetricDimensionsOpts = {
  id: CardId;
  name?: string;
};

export function dataStudioMetricDimensions({
  id,
  name,
}: DataStudioMetricDimensionsOpts) {
  return `${dataStudioMetric({ id, name })}/dimensions`;
}

export type DataStudioMetricDependenciesOpts = {
  id: CardId;
  name?: string;
};

export function dataStudioMetricDependencies({
  id,
  name,
}: DataStudioMetricDependenciesOpts) {
  return `${dataStudioMetric({ id, name })}/dependencies`;
}

export type DataStudioMetricHistoryOpts = {
  id: CardId;
  name?: string;
};

export function dataStudioMetricHistory({
  id,
  name,
}: DataStudioMetricHistoryOpts) {
  return `${dataStudioMetric({ id, name })}/history`;
}

export type DataStudioMetricTestListOpts = {
  id: CardId;
  name?: string;
};

export function dataStudioMetricTestList({
  id,
  name,
}: DataStudioMetricTestListOpts) {
  return `${dataStudioMetric({ id, name })}/tests`;
}

export type DataStudioMetricTestOpts = {
  id: CardId;
  name?: string;
};

export function dataStudioMetricTest(
  { id, name }: DataStudioMetricTestOpts,
  testId: CardTestId,
) {
  return `${dataStudioMetricTestList({ id, name })}/${testId}`;
}

export type DataStudioMetricTestRunsOpts = {
  id: CardId;
  name?: string;
};

export function dataStudioMetricTestRuns(
  { id, name }: DataStudioMetricTestRunsOpts,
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

export type DataStudioTestFixtureOpts = {
  id: TestFixtureId;
  name?: string;
};

export function dataStudioTestFixture({ id, name }: DataStudioTestFixtureOpts) {
  return `${dataStudioTestFixtures()}/${appendNameSlug(id, name)}`;
}

export type DataStudioTestFixtureTestsOpts = {
  id: TestFixtureId;
  name?: string;
};

export function dataStudioTestFixtureTests({
  id,
  name,
}: DataStudioTestFixtureTestsOpts) {
  return `${dataStudioTestFixture({ id, name })}/tests`;
}

export function dataStudioGitSync() {
  return `${dataStudio()}/git-sync`;
}

export type DataStudioSnippetOpts = {
  id: NativeQuerySnippetId;
  name?: string;
};

export function dataStudioSnippet({ id, name }: DataStudioSnippetOpts) {
  return `${dataStudioSnippets()}/${appendNameSlug(id, name)}`;
}

export type DataStudioSnippetDependenciesOpts = {
  id: NativeQuerySnippetId;
  name?: string;
};

export function dataStudioSnippetDependencies({
  id,
  name,
}: DataStudioSnippetDependenciesOpts) {
  return `${dataStudioSnippet({ id, name })}/dependencies`;
}

export function newDataStudioSnippet() {
  return `${dataStudioSnippets()}/new`;
}

export function dataStudioArchivedSnippets() {
  return `${dataStudioSnippets()}/archived`;
}

export type DataStudioActionOpts = {
  id: WritebackActionId;
  name?: string;
};

export function dataStudioAction({ id, name }: DataStudioActionOpts) {
  return `${dataStudioActions()}/${appendNameSlug(id, name)}`;
}

export type DataStudioActionEditOpts = {
  id: WritebackActionId;
  name?: string;
};

export function dataStudioActionEdit({ id, name }: DataStudioActionEditOpts) {
  return `${dataStudioAction({ id, name })}/edit`;
}

export type DataStudioActionFieldsOpts = {
  id: WritebackActionId;
  name?: string;
};

export function dataStudioActionFields(
  { id, name }: DataStudioActionFieldsOpts,
  fieldId?: string,
) {
  const fieldsUrl = `${dataStudioAction({ id, name })}/fields`;
  return fieldId != null
    ? `${fieldsUrl}/${encodeURIComponent(fieldId)}`
    : fieldsUrl;
}

export type DataStudioActionDependenciesOpts = {
  id: WritebackActionId;
  name?: string;
};

export function dataStudioActionDependencies({
  id,
  name,
}: DataStudioActionDependenciesOpts) {
  return `${dataStudioAction({ id, name })}/dependencies`;
}

export type DataStudioActionRunOpts = {
  id: WritebackActionId;
  name?: string;
};

export function dataStudioActionRun({ id, name }: DataStudioActionRunOpts) {
  return `${dataStudioAction({ id, name })}/run`;
}

export type DataStudioActionSettingsOpts = {
  id: WritebackActionId;
  name?: string;
};

export function dataStudioActionSettings({
  id,
  name,
}: DataStudioActionSettingsOpts) {
  return `${dataStudioAction({ id, name })}/settings`;
}

export type DataStudioActionTestListOpts = {
  id: WritebackActionId;
  name?: string;
};

export function dataStudioActionTestList({
  id,
  name,
}: DataStudioActionTestListOpts) {
  return `${dataStudioAction({ id, name })}/tests`;
}

export type DataStudioActionTestOpts = {
  id: WritebackActionId;
  name?: string;
};

export function dataStudioActionTest(
  { id, name }: DataStudioActionTestOpts,
  testId: ActionTestId,
) {
  return `${dataStudioActionTestList({ id, name })}/${testId}`;
}

export type DataStudioActionTestRunsOpts = {
  id: WritebackActionId;
  name?: string;
};

export function dataStudioActionTestRuns(
  { id, name }: DataStudioActionTestRunsOpts,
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

export function dataStudioArchivedActions() {
  return `${dataStudioActions()}/archived`;
}

export function dataStudioSettings() {
  return `${dataStudio()}/settings`;
}
