import type {
  DatabaseId,
  InspectorCard,
  InspectorSource,
  ListTransformGraphRunsResponse,
  ListTransformJobRunsResponse,
  ListTransformRunsResponse,
  PythonTransformTableAliases,
  RunTransformResponse,
  Transform,
  TransformGraphRun,
  TransformJob,
  TransformJobRun,
  TransformOwner,
  TransformRun,
  TransformRunForJobRun,
  TransformSource,
  TransformTag,
  TransformTarget,
  UpdateTransformRequest,
} from "metabase-types/api";

import { EMPTY_NATIVE_QUERY, EMPTY_STRUCTURED_QUERY } from "./query";

export function createMockTransformOwner(
  opts?: Partial<TransformOwner>,
): TransformOwner {
  return {
    id: 1,
    email: "owner@example.com",
    first_name: "Test",
    last_name: "Owner",
    ...opts,
  };
}

export function createMockTransformSource(): TransformSource {
  return {
    type: "query",
    query: EMPTY_STRUCTURED_QUERY,
  };
}

export function createMockPythonTransformSource({
  sourceDatabase = 1,
  sourceTables = [],
  body = "# Python script\nprint('Hello, world!')",
}: {
  sourceDatabase?: DatabaseId;
  sourceTables?: PythonTransformTableAliases;
  body?: string;
}): TransformSource {
  return {
    type: "python",
    body,
    "source-database": sourceDatabase,
    "source-tables": sourceTables,
  };
}

export function createMockTransformTarget(
  opts?: Partial<TransformTarget>,
): TransformTarget {
  const base = {
    type: "table" as const,
    name: "Table",
    schema: null,
    database: 1,
  };

  if (opts?.type === "table-incremental") {
    return {
      ...base,
      ...opts,
      type: "table-incremental",
      "target-incremental-strategy": opts["target-incremental-strategy"] ?? {
        type: "append",
      },
    };
  }

  return {
    ...base,
    ...opts,
    type: "table",
  };
}

export function createMockTransform(opts?: Partial<Transform>): Transform {
  const source = opts?.source ?? createMockTransformSource();

  function getSourceType() {
    if (source.type === "python") {
      return "python";
    } else if (source.type === "query" && "query" in source) {
      return "native";
    }

    return "mbql";
  }

  return {
    id: 1,
    name: "Transform",
    description: null,
    source: createMockTransformSource(),
    source_type: opts?.source_type ?? getSourceType(),
    target: opts?.target ?? createMockTransformTarget(),
    collection_id: null,
    created_at: "2000-01-01T00:00:00Z",
    updated_at: "2000-01-01T00:00:00Z",
    source_readable: true,
    can_write: true,
    ...opts,
  };
}

export function createMockTransformRun(
  opts?: Partial<TransformRun>,
): TransformRun {
  return {
    id: 1,
    status: "succeeded",
    start_time: "2000-01-01T00:00:00Z",
    end_time: "2000-01-01T00:00:00Z",
    message: null,
    run_method: "manual",
    ...opts,
  };
}

export function createMockListTransformRunsResponse(
  opts?: Partial<ListTransformRunsResponse>,
): ListTransformRunsResponse {
  return {
    data: [],
    total: 0,
    limit: null,
    offset: null,
    ...opts,
  };
}

export function createMockTransformJobRun(
  opts?: Partial<TransformJobRun>,
): TransformJobRun {
  return {
    id: 1,
    job_id: 1,
    status: "succeeded",
    run_method: "cron",
    start_time: "2000-01-01T00:00:00Z",
    end_time: "2000-01-01T00:00:00Z",
    message: null,
    is_active: false,
    created_at: "2000-01-01T00:00:00Z",
    updated_at: "2000-01-01T00:00:00Z",
    ...opts,
  };
}

export function createMockListTransformJobRunsResponse(
  opts?: Partial<ListTransformJobRunsResponse>,
): ListTransformJobRunsResponse {
  return {
    data: [],
    total: 0,
    limit: null,
    offset: null,
    ...opts,
  };
}

export function createMockTransformRunForJobRun(
  opts?: Partial<TransformRunForJobRun>,
): TransformRunForJobRun {
  return {
    ...createMockTransformRun(),
    transform_id: 1,
    job_run_id: 1,
    transform_name: "Transform",
    transform_entity_id: null,
    metered_as: null,
    user_id: null,
    ...opts,
  };
}

export function createMockTransformGraphRun(
  opts?: Partial<TransformGraphRun>,
): TransformGraphRun {
  return {
    run_type: "job",
    id: 1,
    entity_id: 1,
    name: "Graph run",
    direction: null,
    transform_count: null,
    run_method: "manual",
    status: "succeeded",
    is_active: false,
    start_time: "2024-01-01T00:00:00Z",
    end_time: "2024-01-01T00:01:00Z",
    message: null,
    user_id: null,
    ...opts,
  };
}

export function createMockListTransformGraphRunsResponse(
  opts?: Partial<ListTransformGraphRunsResponse>,
): ListTransformGraphRunsResponse {
  return {
    data: [],
    total: 0,
    limit: null,
    offset: null,
    ...opts,
  };
}

export function createMockTransformTag(
  opts?: Partial<TransformTag>,
): TransformTag {
  return {
    id: 1,
    name: "Tag",
    created_at: "2000-01-01T00:00:00Z",
    updated_at: "2000-01-01T00:00:00Z",
    can_run: true,
    can_write: true,
    ...opts,
  };
}

export function createMockTransformJob(
  opts?: Partial<TransformJob>,
): TransformJob {
  return {
    id: 1,
    name: "Job",
    description: null,
    schedule: "0 0 0 * * ? *",
    ui_display_type: "cron/builder",
    active: true,
    created_at: "2000-01-01T00:00:00Z",
    updated_at: "2000-01-01T00:00:00Z",
    can_write: true,
    ...opts,
  };
}

export function createMockUpdateTransformRequest(
  opts?: Partial<UpdateTransformRequest>,
): UpdateTransformRequest {
  return {
    id: 1,
    ...opts,
  };
}

export function createMockTransformInspectSource(
  opts?: Partial<InspectorSource>,
): InspectorSource {
  return {
    table_name: "Table",
    column_count: 0,
    fields: [],
    ...opts,
  };
}

export function createMockInspectorCard(
  opts?: Partial<InspectorCard>,
): InspectorCard {
  return {
    id: "card-1",
    title: "Card",
    display: "scalar",
    dataset_query: EMPTY_NATIVE_QUERY,
    metadata: {
      card_type: "table_count",
      dedup_key: ["table-1"],
    },
    ...opts,
  };
}

export function createMockRunTransformResponse(
  opts?: Partial<RunTransformResponse>,
): RunTransformResponse {
  return {
    run_id: 1,
    ...opts,
  };
}
