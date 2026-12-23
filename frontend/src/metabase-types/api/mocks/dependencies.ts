import type {
  ActionDependencyNode,
  ActionDependencyNodeData,
  ActionTestDependencyNode,
  ActionTestDependencyNodeData,
  AnalysisFindingError,
  CardDependencyNode,
  CardDependencyNodeData,
  CardTestDependencyNode,
  CardTestDependencyNodeData,
  DashboardDependencyNode,
  DashboardDependencyNodeData,
  DataAppDependencyNode,
  DataAppDependencyNodeData,
  DependencyEdge,
  DependencyEntry,
  DependencyGraph,
  DocumentDependencyNode,
  DocumentDependencyNodeData,
  HttpRequestSecretDependencyNode,
  HttpRequestValueDependencyNodeData,
  HttpRequestVariableDependencyNode,
  HttpServiceDependencyNode,
  HttpServiceDependencyNodeData,
  ListBreakingGraphNodesRequest,
  ListBreakingGraphNodesResponse,
  ListUnreferencedGraphNodesRequest,
  ListUnreferencedGraphNodesResponse,
  MeasureDependencyNode,
  MeasureDependencyNodeData,
  MeasureTestDependencyNode,
  MeasureTestDependencyNodeData,
  SandboxDependencyNode,
  SandboxDependencyNodeData,
  SegmentDependencyNode,
  SegmentDependencyNodeData,
  SegmentTestDependencyNode,
  SegmentTestDependencyNodeData,
  SnippetDependencyNode,
  SnippetDependencyNodeData,
  TableDependencyNode,
  TableDependencyNodeData,
  TestFixtureDependencyNode,
  TestFixtureDependencyNodeData,
  TransformDependencyNode,
  TransformDependencyNodeData,
  TransformTestDependencyNode,
  TransformTestDependencyNodeData,
} from "metabase-types/api";

import { createMockUserInfo } from "./user";

export function createMockDependencyEntry(
  opts?: Partial<DependencyEntry>,
): DependencyEntry {
  return {
    id: 1,
    type: "table",
    ...opts,
  };
}

export function createMockAnalysisFindingError(
  opts?: Partial<AnalysisFindingError>,
): AnalysisFindingError {
  return {
    id: 1,
    analyzed_entity_id: 1,
    analyzed_entity_type: "card",
    error_type: "missing-column",
    ...opts,
  };
}

export function createMockTableDependencyNodeData(
  opts?: Partial<TableDependencyNodeData>,
): TableDependencyNodeData {
  return {
    name: "table",
    display_name: "Table",
    description: null,
    db_id: 1,
    schema: "public",
    ...opts,
  };
}

export function createMockTransformDependencyNodeData(
  opts?: Partial<TransformDependencyNodeData>,
): TransformDependencyNodeData {
  return {
    name: "Transform",
    description: null,
    created_at: "2020-01-01T00:00:00Z",
    ...opts,
  };
}

export function createMockCardDependencyNodeData(
  opts?: Partial<CardDependencyNodeData>,
): CardDependencyNodeData {
  return {
    name: "Card",
    description: null,
    type: "question",
    display: "table",
    query_type: "query",
    dashboard_id: 1,
    collection_id: null,
    result_metadata: [],
    dashboard: null,
    created_at: "2020-01-01T00:00:00Z",
    ...opts,
  };
}

export function createMockTableDependencyNode(
  opts?: Partial<TableDependencyNode>,
): TableDependencyNode {
  return {
    id: 1,
    type: "table",
    data: createMockTableDependencyNodeData(),
    dependents_count: {},
    ...opts,
  };
}

export function createMockCardDependencyNode(
  opts?: Partial<CardDependencyNode>,
): CardDependencyNode {
  return {
    id: 1,
    type: "card",
    data: createMockCardDependencyNodeData(),
    dependents_count: {},
    ...opts,
  };
}

export function createMockTransformDependencyNode(
  opts?: Partial<TransformDependencyNode>,
): TransformDependencyNode {
  return {
    id: 1,
    type: "transform",
    data: createMockTransformDependencyNodeData(),
    dependents_count: {},
    ...opts,
  };
}

export function createMockSnippetDependencyNode(
  opts?: Partial<SnippetDependencyNode>,
): SnippetDependencyNode {
  return {
    id: 1,
    type: "snippet",
    data: createMockSnippetDependencyNodeData(),
    dependents_count: {},
    ...opts,
  };
}

export function createMockDependencyEdge(
  opts?: Partial<DependencyEdge>,
): DependencyEdge {
  return {
    from_entity_id: 1,
    from_entity_type: "card",
    to_entity_id: 1,
    to_entity_type: "table",
    ...opts,
  };
}

export function createMockDependencyGraph(
  opts: Partial<DependencyGraph> = {},
): DependencyGraph {
  return {
    nodes: [],
    edges: [],
    ...opts,
  };
}

export function createMockSnippetDependencyNodeData(
  opts?: Partial<SnippetDependencyNodeData>,
): SnippetDependencyNodeData {
  return {
    name: "Snippet",
    description: null,
    created_at: "2020-01-01T00:00:00Z",
    creator_id: 1,
    collection_id: null,
    ...opts,
  };
}

export function createMockSegmentDependencyNodeData(
  opts?: Partial<SegmentDependencyNodeData>,
): SegmentDependencyNodeData {
  return {
    name: "Segment",
    description: "",
    table_id: 1,
    created_at: "2020-01-01T00:00:00Z",
    creator_id: 1,
    ...opts,
  };
}

export function createMockSegmentDependencyNode(
  opts?: Partial<SegmentDependencyNode>,
): SegmentDependencyNode {
  return {
    id: 1,
    type: "segment",
    data: createMockSegmentDependencyNodeData(),
    dependents_count: {},
    ...opts,
  };
}

export function createMockDashboardDependencyNodeData(
  opts?: Partial<DashboardDependencyNodeData>,
): DashboardDependencyNodeData {
  // Unjustified type cast. FIXME
  return {
    name: "Dashboard",
    description: null,
    created_at: "2020-01-01T00:00:00Z",
    collection_id: null,
    moderation_reviews: [],
    ...opts,
  } as DashboardDependencyNodeData;
}

export function createMockDashboardDependencyNode(
  opts?: Partial<DashboardDependencyNode>,
): DashboardDependencyNode {
  return {
    id: 1,
    type: "dashboard",
    data: createMockDashboardDependencyNodeData(),
    dependents_count: {},
    ...opts,
  };
}

export function createMockDocumentDependencyNodeData(
  opts?: Partial<DocumentDependencyNodeData>,
): DocumentDependencyNodeData {
  // Unjustified type cast. FIXME
  return {
    name: "Document",
    created_at: "2020-01-01T00:00:00Z",
    collection_id: null,
    ...opts,
  } as DocumentDependencyNodeData;
}

export function createMockDocumentDependencyNode(
  opts?: Partial<DocumentDependencyNode>,
): DocumentDependencyNode {
  return {
    id: 1,
    type: "document",
    data: createMockDocumentDependencyNodeData(),
    dependents_count: {},
    ...opts,
  };
}

export function createMockSandboxDependencyNodeData(
  opts?: Partial<SandboxDependencyNodeData>,
): SandboxDependencyNodeData {
  return {
    table_id: 1,
    ...opts,
  };
}

export function createMockSandboxDependencyNode(
  opts?: Partial<SandboxDependencyNode>,
): SandboxDependencyNode {
  return {
    id: 1,
    type: "sandbox",
    data: createMockSandboxDependencyNodeData(),
    dependents_count: {},
    ...opts,
  };
}

export function createMockMeasureDependencyNodeData(
  opts?: Partial<MeasureDependencyNodeData>,
): MeasureDependencyNodeData {
  return {
    name: "Measure",
    description: null,
    table_id: 1,
    created_at: "2020-01-01T00:00:00Z",
    creator_id: 1,
    ...opts,
  };
}

export function createMockMeasureDependencyNode(
  opts?: Partial<MeasureDependencyNode>,
): MeasureDependencyNode {
  return {
    id: 1,
    type: "measure",
    data: createMockMeasureDependencyNodeData(),
    dependents_count: {},
    ...opts,
  };
}

export function createMockActionDependencyNodeData(
  opts?: Partial<ActionDependencyNodeData>,
): ActionDependencyNodeData {
  return {
    name: "Action",
    description: null,
    type: "query",
    model_id: null,
    created_at: "2020-01-01T00:00:00Z",
    creator_id: 1,
    creator: createMockUserInfo(),
    collection_id: null,
    ...opts,
  };
}

export function createMockActionDependencyNode(
  opts?: Partial<ActionDependencyNode>,
): ActionDependencyNode {
  return {
    id: 1,
    type: "action",
    data: createMockActionDependencyNodeData(),
    dependents_count: {},
    ...opts,
  };
}

export function createMockDataAppDependencyNodeData(
  opts?: Partial<DataAppDependencyNodeData>,
): DataAppDependencyNodeData {
  return {
    slug: "data-app",
    name: "Data app",
    description: null,
    created_at: "2020-01-01T00:00:00Z",
    ...opts,
  };
}

export function createMockDataAppDependencyNode(
  opts?: Partial<DataAppDependencyNode>,
): DataAppDependencyNode {
  return {
    id: 1,
    type: "data-app",
    data: createMockDataAppDependencyNodeData(),
    dependents_count: {},
    ...opts,
  };
}

const MOCK_SAVED_TEST_NODE_DATA = {
  name: "Test",
  description: null,
  created_at: "2020-01-01T00:00:00Z",
  creator_id: 1,
  last_run: null,
};

export function createMockTransformTestDependencyNodeData(
  opts?: Partial<TransformTestDependencyNodeData>,
): TransformTestDependencyNodeData {
  return {
    ...MOCK_SAVED_TEST_NODE_DATA,
    creator: createMockUserInfo(),
    transform_id: 1,
    transform: { id: 1, name: "Transform" },
    ...opts,
  };
}

export function createMockTransformTestDependencyNode(
  opts?: Partial<TransformTestDependencyNode>,
): TransformTestDependencyNode {
  return {
    id: 1,
    type: "transform-test",
    data: createMockTransformTestDependencyNodeData(),
    dependents_count: {},
    ...opts,
  };
}

export function createMockCardTestDependencyNodeData(
  opts?: Partial<CardTestDependencyNodeData>,
): CardTestDependencyNodeData {
  return {
    ...MOCK_SAVED_TEST_NODE_DATA,
    creator: createMockUserInfo(),
    card_id: 1,
    card: { id: 1, name: "Question", type: "question" },
    ...opts,
  };
}

export function createMockCardTestDependencyNode(
  opts?: Partial<CardTestDependencyNode>,
): CardTestDependencyNode {
  return {
    id: 1,
    type: "card-test",
    data: createMockCardTestDependencyNodeData(),
    dependents_count: {},
    ...opts,
  };
}

export function createMockSegmentTestDependencyNodeData(
  opts?: Partial<SegmentTestDependencyNodeData>,
): SegmentTestDependencyNodeData {
  return {
    ...MOCK_SAVED_TEST_NODE_DATA,
    creator: createMockUserInfo(),
    segment_id: 1,
    segment: {
      id: 1,
      name: "Segment",
      table: { id: 1, db_id: 1, schema: "PUBLIC" },
    },
    ...opts,
  };
}

export function createMockSegmentTestDependencyNode(
  opts?: Partial<SegmentTestDependencyNode>,
): SegmentTestDependencyNode {
  return {
    id: 1,
    type: "segment-test",
    data: createMockSegmentTestDependencyNodeData(),
    dependents_count: {},
    ...opts,
  };
}

export function createMockMeasureTestDependencyNodeData(
  opts?: Partial<MeasureTestDependencyNodeData>,
): MeasureTestDependencyNodeData {
  return {
    ...MOCK_SAVED_TEST_NODE_DATA,
    creator: createMockUserInfo(),
    measure_id: 1,
    measure: {
      id: 1,
      name: "Measure",
      table: { id: 1, db_id: 1, schema: "PUBLIC" },
    },
    ...opts,
  };
}

export function createMockMeasureTestDependencyNode(
  opts?: Partial<MeasureTestDependencyNode>,
): MeasureTestDependencyNode {
  return {
    id: 1,
    type: "measure-test",
    data: createMockMeasureTestDependencyNodeData(),
    dependents_count: {},
    ...opts,
  };
}

export function createMockActionTestDependencyNodeData(
  opts?: Partial<ActionTestDependencyNodeData>,
): ActionTestDependencyNodeData {
  return {
    ...MOCK_SAVED_TEST_NODE_DATA,
    creator: createMockUserInfo(),
    action_id: 1,
    action: { id: 1, name: "Action", model_id: null },
    ...opts,
  };
}

export function createMockActionTestDependencyNode(
  opts?: Partial<ActionTestDependencyNode>,
): ActionTestDependencyNode {
  return {
    id: 1,
    type: "action-test",
    data: createMockActionTestDependencyNodeData(),
    dependents_count: {},
    ...opts,
  };
}

export function createMockTestFixtureDependencyNodeData(
  opts?: Partial<TestFixtureDependencyNodeData>,
): TestFixtureDependencyNodeData {
  return {
    name: "Fixture",
    created_at: "2020-01-01T00:00:00Z",
    creator_id: 1,
    creator: createMockUserInfo(),
    ...opts,
  };
}

export function createMockHttpRequestValueDependencyNodeData(
  opts?: Partial<HttpRequestValueDependencyNodeData>,
): HttpRequestValueDependencyNodeData {
  return {
    name: "crm_api_token",
    created_at: "2020-01-01T00:00:00Z",
    service_id: 1,
    ...opts,
  };
}

export function createMockTestFixtureDependencyNode(
  opts?: Partial<TestFixtureDependencyNode>,
): TestFixtureDependencyNode {
  return {
    id: 1,
    type: "test-fixture",
    data: createMockTestFixtureDependencyNodeData(),
    dependents_count: {},
    ...opts,
  };
}

export function createMockHttpRequestSecretDependencyNode(
  opts?: Partial<HttpRequestSecretDependencyNode>,
): HttpRequestSecretDependencyNode {
  return {
    id: 1,
    type: "http-action-secret",
    data: createMockHttpRequestValueDependencyNodeData(),
    dependents_count: {},
    ...opts,
  };
}

export function createMockHttpRequestVariableDependencyNode(
  opts?: Partial<HttpRequestVariableDependencyNode>,
): HttpRequestVariableDependencyNode {
  return {
    id: 1,
    type: "http-action-variable",
    data: createMockHttpRequestValueDependencyNodeData({
      name: "crm_base_url",
    }),
    dependents_count: {},
    ...opts,
  };
}

export function createMockHttpServiceDependencyNodeData(
  opts?: Partial<HttpServiceDependencyNodeData>,
): HttpServiceDependencyNodeData {
  return {
    name: "CRM",
    created_at: "2020-01-01T00:00:00Z",
    ...opts,
  };
}

export function createMockHttpServiceDependencyNode(
  opts?: Partial<HttpServiceDependencyNode>,
): HttpServiceDependencyNode {
  return {
    id: 1,
    type: "http-action-service",
    data: createMockHttpServiceDependencyNodeData(),
    dependents_count: {},
    ...opts,
  };
}

export function createMockListBrokenGraphNodesRequest(
  opts?: Partial<ListBreakingGraphNodesRequest>,
): ListBreakingGraphNodesRequest {
  return {
    ...opts,
  };
}

export function createMockListBrokenGraphNodesResponse(
  opts?: Partial<ListBreakingGraphNodesResponse>,
): ListBreakingGraphNodesResponse {
  return {
    data: [],
    total: 0,
    limit: null,
    offset: null,
    ...opts,
  };
}

export function createMockListUnreferencedGraphNodesRequest(
  opts?: Partial<ListUnreferencedGraphNodesRequest>,
): ListUnreferencedGraphNodesRequest {
  return {
    ...opts,
  };
}

export function createMockListUnreferencedGraphNodesResponse(
  opts?: Partial<ListUnreferencedGraphNodesResponse>,
): ListUnreferencedGraphNodesResponse {
  return {
    data: [],
    total: 0,
    limit: null,
    offset: null,
    ...opts,
  };
}
