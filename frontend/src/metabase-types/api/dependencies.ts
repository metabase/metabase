// IMPORTANT: The field selections in the *DependencyNodeData types below
// MUST be kept in sync with the backend field selections in:
// enterprise/backend/src/metabase_enterprise/dependencies/api.clj
// (See entity-select-fields map)

import type { WritebackActionBase, WritebackActionType } from "./actions";
import type { Card, CardQueryType, CardType } from "./card";
import type { Collection } from "./collection";
import type { Dashboard } from "./dashboard";
import type { DataApp } from "./data-app";
import type {
  ActionTest,
  CardTest,
  MeasureTest,
  SegmentTest,
  TransformTest,
} from "./data-test";
import type { DataTestRun } from "./data-test-run";
import type { Document } from "./document";
import type {
  HttpActionType,
  HttpService,
  HttpServiceId,
  StoredHttpRequestSecret,
  StoredHttpRequestVariable,
} from "./http-actions";
import type { Measure } from "./measure";
import type { PaginationRequest, PaginationResponse } from "./pagination";
import type { Segment } from "./segment";
import type { NativeQuerySnippet } from "./snippets";
import type { SortDirection } from "./sorting";
import type { Table, TableId } from "./table";
import type { Transform } from "./transform";
import type { UserId, UserInfo } from "./user";

export type GetDependencyCountsRequest = {
  "breaking-types"?: DependencyType[];
  "breaking-card-types"?: CardType[];
  "breaking-include-personal-collections"?: boolean;
  "unreferenced-types"?: DependencyType[];
  "unreferenced-card-types"?: CardType[];
  "unreferenced-include-personal-collections"?: boolean;
};

export type DependencyCountsResponse = {
  breaking: number;
  unreferenced: number;
};

export type DependencyId = number;

export const DEPENDENCY_TYPES = [
  "card",
  "table",
  "transform",
  "snippet",
  "dashboard",
  "document",
  "sandbox",
  "segment",
  "measure",
  "action",
  "data-app",
  "transform-test",
  "card-test",
  "segment-test",
  "measure-test",
  "action-test",
  "test-fixture",
  "http-action-secret",
  "http-action-variable",
  "http-action-service",
] as const;
export type DependencyType = (typeof DEPENDENCY_TYPES)[number];

export const DEPENDENCY_GROUP_TYPES = [
  "question",
  "model",
  "metric",
  "table",
  "transform",
  "snippet",
  "dashboard",
  "document",
  "sandbox",
  "segment",
  "measure",
  "action",
  "data-app",
  "transform-test",
  "question-test",
  "model-test",
  "metric-test",
  "segment-test",
  "measure-test",
  "action-test",
  "test-fixture",
  "http-action-secret",
  "http-action-variable",
  "http-action-service",
] as const;
export type DependencyGroupType = (typeof DEPENDENCY_GROUP_TYPES)[number];

export const DEPENDENCY_TEST_GROUP_TYPES = [
  "transform-test",
  "question-test",
  "model-test",
  "metric-test",
  "segment-test",
  "measure-test",
  "action-test",
  "test-fixture",
] as const satisfies readonly DependencyGroupType[];

export type DependencyEntry = {
  id: DependencyId;
  type: DependencyType;
};

export type DependentsCount = Partial<Record<DependencyGroupType, number>>;

type BaseDependencyNode<TType extends DependencyType, TData> = {
  id: DependencyId;
  type: TType;
  data: TData;
  dependents_count?: DependentsCount | null;
  dependents_errors?: AnalysisFindingError[] | null;
};

export type TableDependencyNodeData = Pick<
  Table,
  | "name"
  | "display_name"
  | "description"
  | "db_id"
  | "schema"
  | "db"
  | "fields"
  | "transform"
  | "owner"
> & { table_id?: TableId };

export type TransformDependencyNodeData = Pick<
  Transform,
  "name" | "description" | "table" | "creator" | "created_at" | "owner"
>;

export type CardDependencyNodeData = Pick<
  Card,
  | "name"
  | "description"
  | "type"
  | "display"
  | "database_id"
  | "collection_id"
  | "collection"
  | "dashboard_id"
  | "dashboard"
  | "document_id"
  | "document"
  | "result_metadata"
  | "creator"
  | "created_at"
  | "last-edit-info"
> & {
  view_count?: number | null;
  query_type?: CardQueryType;
};

export type SnippetDependencyNodeData = Pick<
  NativeQuerySnippet,
  | "name"
  | "description"
  | "creator_id"
  | "creator"
  | "created_at"
  | "collection_id"
  | "collection"
>;

export type DashboardDependencyNodeData = Pick<
  Dashboard,
  | "name"
  | "description"
  | "created_at"
  | "creator"
  | "last-edit-info"
  | "collection_id"
  | "collection"
  | "moderation_reviews"
  | "view_count"
>;

export type DocumentDependencyNodeData = Pick<
  Document,
  | "name"
  | "created_at"
  | "creator"
  | "collection_id"
  | "collection"
  | "view_count"
>;

export type SandboxDependencyNodeData = {
  table_id: TableId;
  table?: Table | null;
};

export type TableDependencyNode = BaseDependencyNode<
  "table",
  TableDependencyNodeData
>;

export type TransformDependencyNode = BaseDependencyNode<
  "transform",
  TransformDependencyNodeData
>;

export type CardDependencyNode = BaseDependencyNode<
  "card",
  CardDependencyNodeData
>;

export type SnippetDependencyNode = BaseDependencyNode<
  "snippet",
  SnippetDependencyNodeData
>;

export type DashboardDependencyNode = BaseDependencyNode<
  "dashboard",
  DashboardDependencyNodeData
>;

export type DocumentDependencyNode = BaseDependencyNode<
  "document",
  DocumentDependencyNodeData
>;

export type SandboxDependencyNode = BaseDependencyNode<
  "sandbox",
  SandboxDependencyNodeData
>;

export type SegmentDependencyNodeData = Pick<
  Segment,
  "name" | "description" | "table_id" | "created_at" | "creator_id" | "creator"
> & {
  table?: Table | null;
};

export type SegmentDependencyNode = BaseDependencyNode<
  "segment",
  SegmentDependencyNodeData
>;

export type MeasureDependencyNodeData = Pick<
  Measure,
  "name" | "description" | "table_id" | "created_at" | "creator_id" | "creator"
> & {
  table?: Table | null;
};

export type MeasureDependencyNode = BaseDependencyNode<
  "measure",
  MeasureDependencyNodeData
>;

export type ActionDependencyNodeData = Pick<
  WritebackActionBase,
  | "name"
  | "description"
  | "model_id"
  | "parameters"
  | "created_at"
  | "creator_id"
  | "creator"
  | "collection_id"
> & {
  type: WritebackActionType | HttpActionType;
  collection?: Collection | null;
};

export type ActionDependencyNode = BaseDependencyNode<
  "action",
  ActionDependencyNodeData
>;

// The API sends `description` and `created_at` to admins only.
export type DataAppDependencyNodeData = Pick<DataApp, "slug" | "name"> &
  Partial<Pick<DataApp, "description" | "created_at">>;

export type DataAppDependencyNode = BaseDependencyNode<
  "data-app",
  DataAppDependencyNodeData
>;

// The backend sends `last_run` for every type of test, including measure tests.
type SavedTestDependencyNodeData<
  TTest extends Pick<
    CardTest,
    "name" | "description" | "created_at" | "creator_id"
  >,
> = Pick<TTest, "name" | "description" | "created_at" | "creator_id"> & {
  creator?: UserInfo;
  last_run?: DataTestRun | null;
};

export type TransformTestDependencyNodeData =
  SavedTestDependencyNodeData<TransformTest> &
    Pick<TransformTest, "transform_id"> & {
      transform?: Pick<Transform, "id" | "name"> | null;
    };

export type DependencySubjectCollection = Pick<
  Collection,
  "id" | "name" | "is_personal" | "type" | "namespace"
>;

export type CardTestDependencyNodeData = SavedTestDependencyNodeData<CardTest> &
  Pick<CardTest, "card_id"> & {
    card?:
      | (Pick<Card, "id" | "name" | "type"> & {
          collection?: DependencySubjectCollection | null;
        })
      | null;
  };

export type SegmentTestDependencyNodeData =
  SavedTestDependencyNodeData<SegmentTest> &
    Pick<SegmentTest, "segment_id"> & {
      segment?:
        | (Pick<Segment, "id" | "name"> & {
            table?: Pick<Table, "id" | "db_id" | "schema"> | null;
          })
        | null;
    };

export type MeasureTestDependencyNodeData =
  SavedTestDependencyNodeData<MeasureTest> &
    Pick<MeasureTest, "measure_id"> & {
      measure?:
        | (Pick<Measure, "id" | "name"> & {
            table?: Pick<Table, "id" | "db_id" | "schema"> | null;
          })
        | null;
    };

export type ActionTestDependencyNodeData =
  SavedTestDependencyNodeData<ActionTest> &
    Pick<ActionTest, "action_id"> & {
      action?:
        | (Pick<WritebackActionBase, "id" | "name" | "model_id"> & {
            collection?: DependencySubjectCollection | null;
          })
        | null;
    };

export type TestFixtureDependencyNodeData = {
  name: string;
  created_at: string;
  creator_id: UserId;
  creator?: UserInfo;
};

export type TransformTestDependencyNode = BaseDependencyNode<
  "transform-test",
  TransformTestDependencyNodeData
>;

export type CardTestDependencyNode = BaseDependencyNode<
  "card-test",
  CardTestDependencyNodeData
>;

export type SegmentTestDependencyNode = BaseDependencyNode<
  "segment-test",
  SegmentTestDependencyNodeData
>;

export type MeasureTestDependencyNode = BaseDependencyNode<
  "measure-test",
  MeasureTestDependencyNodeData
>;

export type ActionTestDependencyNode = BaseDependencyNode<
  "action-test",
  ActionTestDependencyNodeData
>;

export type TestFixtureDependencyNode = BaseDependencyNode<
  "test-fixture",
  TestFixtureDependencyNodeData
>;

// The API sends these nodes to superusers only, and never a secret's value.
export type HttpRequestValueDependencyNodeData = Pick<
  StoredHttpRequestSecret | StoredHttpRequestVariable,
  "name" | "created_at"
> & {
  /** The id of its service, whose page shows it; null when its service is gone. */
  service_id: HttpServiceId | null;
};

export type HttpRequestSecretDependencyNode = BaseDependencyNode<
  "http-action-secret",
  HttpRequestValueDependencyNodeData
>;

export type HttpRequestVariableDependencyNode = BaseDependencyNode<
  "http-action-variable",
  HttpRequestValueDependencyNodeData
>;

export type HttpServiceDependencyNodeData = Pick<
  HttpService,
  "name" | "created_at"
>;

export type HttpServiceDependencyNode = BaseDependencyNode<
  "http-action-service",
  HttpServiceDependencyNodeData
>;

export type DependencyNode =
  | TableDependencyNode
  | TransformDependencyNode
  | CardDependencyNode
  | SnippetDependencyNode
  | DashboardDependencyNode
  | DocumentDependencyNode
  | SandboxDependencyNode
  | SegmentDependencyNode
  | MeasureDependencyNode
  | ActionDependencyNode
  | DataAppDependencyNode
  | TransformTestDependencyNode
  | CardTestDependencyNode
  | SegmentTestDependencyNode
  | MeasureTestDependencyNode
  | ActionTestDependencyNode
  | TestFixtureDependencyNode
  | HttpRequestSecretDependencyNode
  | HttpRequestVariableDependencyNode
  | HttpServiceDependencyNode;

export type AnalysisFindingErrorId = number;

export const ANALYSIS_FINDING_ERROR_TYPES = [
  "missing-table",
  "missing-card",
  "missing-column",
  "missing-table-alias",
  "duplicate-column",
  "syntax-error",
  "validation-exception-error",
  "test-refusal",
] as const;
export type AnalysisFindingErrorType =
  (typeof ANALYSIS_FINDING_ERROR_TYPES)[number];

export type AnalysisFindingError = {
  id: AnalysisFindingErrorId;
  analyzed_entity_id: DependencyId;
  analyzed_entity_type: DependencyType;
  source_entity_id?: DependencyId | null;
  source_entity_type?: DependencyType | null;
  error_type: AnalysisFindingErrorType;
  error_detail?: string | null;
};

export type DependencyEdge = {
  from_entity_id: DependencyId;
  from_entity_type: DependencyType;
  to_entity_id: DependencyId;
  to_entity_type: DependencyType;
};

export type DependencyGraph = {
  nodes: DependencyNode[];
  edges: DependencyEdge[];
};

export type GetDependencyGraphRequest = {
  id: DependencyId;
  type: DependencyType;
};

export type ListNodeDependentsRequest = {
  id: DependencyId;
  type: DependencyType;
  "dependent-types"?: DependencyType[];
  "dependent-card-types"?: CardType[];
  "dependent-card-test-types"?: CardType[];
  query?: string;
  "include-personal-collections"?: boolean;
  archived?: boolean;
  "sort-column"?: DependencySortColumn;
  "sort-direction"?: SortDirection;
};

export const DEPENDENCY_SORT_COLUMNS = [
  "name",
  "location",
  "view-count",
  "dependents-errors",
  "dependents-with-errors",
] as const;
export type DependencySortColumn = (typeof DEPENDENCY_SORT_COLUMNS)[number];

export type ListBreakingGraphNodesRequest = PaginationRequest & {
  types?: DependencyType[];
  "card-types"?: CardType[];
  query?: string;
  "include-personal-collections"?: boolean;
  "sort-column"?: DependencySortColumn;
  "sort-direction"?: SortDirection;
};

export type ListBreakingGraphNodesResponse = PaginationResponse & {
  data: DependencyNode[];
};

export type ListBrokenGraphNodesRequest = {
  id: DependencyId;
  type: DependencyType;
  "dependent-types"?: DependencyType[];
  "dependent-card-types"?: CardType[];
  "dependent-card-test-types"?: CardType[];
  "include-personal-collections"?: boolean;
  "sort-column"?: DependencySortColumn;
  "sort-direction"?: SortDirection;
};

export type ListUnreferencedGraphNodesRequest = PaginationRequest & {
  types?: DependencyType[];
  "card-types"?: CardType[];
  query?: string;
  "include-personal-collections"?: boolean;
  "sort-column"?: DependencySortColumn;
  "sort-direction"?: SortDirection;
};

export type ListUnreferencedGraphNodesResponse = PaginationResponse & {
  data: DependencyNode[];
};

export type DependencyDiagnosticsUserParams = {
  group_types?: DependencyGroupType[];
  include_personal_collections?: boolean;
  sort_column?: DependencySortColumn;
  sort_direction?: SortDirection;
};
