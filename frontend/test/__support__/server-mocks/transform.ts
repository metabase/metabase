import fetchMock, { type RouteResponse } from "fetch-mock";

import type {
  BaseEntityId,
  CollectionId,
  DagTransform,
  Dataset,
  InspectorDiscoveryResponse,
  InspectorLens,
  InspectorLensId,
  ListTransformGraphRunsResponse,
  ListTransformJobRunsResponse,
  ListTransformRunsResponse,
  PythonLibrary,
  RunTransformDagResponse,
  RunTransformResponse,
  Transform,
  TransformDagRunId,
  TransformId,
  TransformJob,
  TransformJobId,
  TransformJobRunId,
  TransformRunForJobRun,
  TransformTag,
  TransformTagId,
} from "metabase-types/api";

import type { MockResponse } from "./types";

export function setupListTransformRunsEndpoint(
  response: MockResponse<ListTransformRunsResponse>,
) {
  fetchMock.get(`path:/api/transform/run`, response);
}

export function setupListTransformGraphRunsEndpoint(
  response: ListTransformGraphRunsResponse,
) {
  fetchMock.get(`path:/api/transform/runs`, response);
}

export function setupListTransformsEndpoint(
  transforms: Transform[],
  {
    delay,
    responseGate,
  }: {
    delay?: number;
    /** The response waits until this promise settles. */
    responseGate?: Promise<unknown>;
  } = {},
) {
  fetchMock.get(
    `path:/api/transform`,
    responseGate ? () => responseGate.then(() => transforms) : transforms,
    { delay },
  );
}

export function setupListTransformsEndpointError(status: number) {
  fetchMock.get(`path:/api/transform`, status);
}

export function setupGetTransformEndpoint(
  transform: Transform,
  response: MockResponse<Transform> = transform,
  { delay }: { delay?: number } = {},
) {
  fetchMock.get(`path:/api/transform/${transform.id}`, response, { delay });
}

export function setupCreateTransformEndpoint(
  response: MockResponse<Transform>,
) {
  fetchMock.post("path:/api/transform", response);
}

export function setupGetTransformByEntityIdEndpoint(
  entityId: BaseEntityId,
  transform: Transform,
) {
  fetchMock.get(`path:/api/transform/${entityId}`, transform);
}

export function setupUpdateTransformEndpoint(
  transformId: TransformId,
  response: RouteResponse,
) {
  fetchMock.put(`path:/api/transform/${transformId}`, response);
}

export function setupDeleteTransformEndpoint(transformId: TransformId) {
  fetchMock.delete(`path:/api/transform/${transformId}`, 204);
}

export function setupDeleteTransformsFolderEndpoint(
  collectionId: CollectionId,
  response: RouteResponse = 204,
) {
  fetchMock.delete(`path:/api/transform/collection/${collectionId}`, response);
}

export function setupListTransformTagsEndpoint(
  tags: MockResponse<TransformTag[]>,
) {
  fetchMock.get(`path:/api/transform-tag`, tags);
}

export function setupCreateTransformTagEndpoint(
  tag: MockResponse<TransformTag>,
) {
  fetchMock.post(`path:/api/transform-tag`, tag);
}

export function setupUpdateTransformTagEndpoint(
  tagId: TransformTagId,
  response: RouteResponse,
) {
  fetchMock.put(`path:/api/transform-tag/${tagId}`, response);
}

export function setupDeleteTransformTagEndpoint(
  tagId: TransformTagId,
  response: RouteResponse = 204,
) {
  fetchMock.delete(`path:/api/transform-tag/${tagId}`, response);
}

export function setupListTransformJobsEndpoint(
  jobs: MockResponse<TransformJob[]>,
) {
  fetchMock.get(`path:/api/transform-job`, jobs);
}

export function setupListTransformJobTransformsEndpoint(
  jobId: TransformJobId,
  transforms: Transform[],
  options?: { delay?: number },
) {
  fetchMock.get(
    `path:/api/transform-job/${jobId}/transforms`,
    transforms,
    options,
  );
}

export function setupListTransformJobTransformsEndpointWithError(
  jobId: TransformJobId,
  error?: unknown,
) {
  fetchMock.get(`path:/api/transform-job/${jobId}/transforms`, {
    status: 500,
    body: error,
  });
}

export function setupGetTransformJobEndpoint(
  job: Pick<TransformJob, "id">,
  response: RouteResponse = job,
) {
  fetchMock.get(`path:/api/transform-job/${job.id}`, response);
}

export function setupListTransformJobRunsEndpoint(
  jobId: TransformJobId,
  response: ListTransformJobRunsResponse | (() => ListTransformJobRunsResponse),
) {
  fetchMock.get(`path:/api/transform-job/${jobId}/runs`, response);
}

export function setupListJobRunTransformRunsEndpoint(
  jobId: TransformJobId,
  runId: TransformJobRunId,
  runs: TransformRunForJobRun[] | (() => TransformRunForJobRun[]),
) {
  fetchMock.get(
    `path:/api/transform-job/${jobId}/runs/${runId}/transform-runs`,
    runs,
  );
}

export function setupListDagTransformsEndpoint(
  transformId: TransformId,
  transforms: DagTransform[],
) {
  fetchMock.get(
    `path:/api/transform/${transformId}/dag-transforms`,
    transforms,
  );
}

export function setupRunTransformDagEndpoint(
  transformId: TransformId,
  response: RunTransformDagResponse = {
    message: "DAG run started",
    dag_run_id: 1,
  },
) {
  fetchMock.post(`path:/api/transform/${transformId}/run-dag`, response);
}

export function setupListDagRunTransformRunsEndpoint(
  dagRunId: TransformDagRunId,
  runs: TransformRunForJobRun[] | (() => TransformRunForJobRun[]),
) {
  fetchMock.get(`path:/api/transform-dag-run/${dagRunId}/transform-runs`, runs);
}

export function setupCancelJobRunEndpoint(
  jobId: TransformJobId,
  runId: TransformJobRunId,
) {
  fetchMock.post(`path:/api/transform-job/${jobId}/runs/${runId}/cancel`, 204);
}

export function setupCreateTransformJobEndpoint(response: RouteResponse) {
  fetchMock.post("path:/api/transform-job", response);
}

export function setupUpdateTransformJobEndpoint(
  job: TransformJob,
  response: RouteResponse = job,
) {
  fetchMock.put(`path:/api/transform-job/${job.id}`, response);
}

export function setupBulkUpdateTransformJobsActiveEndpoint(
  response: RouteResponse,
) {
  fetchMock.put("path:/api/transform-job/active", response);
}

export function setupRunTransformJobEndpoint(jobId: TransformJobId) {
  fetchMock.post(`path:/api/transform-job/${jobId}/run`, 200);
}

export function setupDeleteTransformJobEndpoint(
  jobId: TransformJobId,
  response: RouteResponse = 200,
) {
  fetchMock.delete(`path:/api/transform-job/${jobId}`, response);
}

export function setupDeleteTransformJobEndpointWithError(
  jobId: TransformJobId,
) {
  fetchMock.delete(`path:/api/transform-job/${jobId}`, 500);
}

export function setupRunTransformEndpoint(
  transformId: TransformId,
  response: MockResponse<RunTransformResponse>,
) {
  fetchMock.post(`path:/api/transform/${transformId}/run`, response);
}

export function setupInspectorDiscoveryEndpoint(
  transformId: TransformId,
  response: MockResponse<InspectorDiscoveryResponse>,
) {
  fetchMock.get(`path:/api/ee/transforms/${transformId}/inspect`, response);
}

export function setupInspectorLensEndpoint(
  transformId: TransformId,
  lensId: InspectorLensId,
  response: MockResponse<InspectorLens>,
) {
  fetchMock.get(
    `path:/api/ee/transforms/${transformId}/inspect/${lensId}`,
    response,
  );
}

export function setupRunInspectorQueryEndpoint(
  transformId: TransformId,
  lensId: InspectorLensId,
  response: MockResponse<Dataset>,
  { delayMs }: { delayMs?: number } = {},
) {
  fetchMock.post(
    `path:/api/ee/transforms/${transformId}/inspect/${lensId}/query`,
    response,
    { delay: delayMs },
  );
}

export function setupGetPythonLibraryEndpoint(library: PythonLibrary) {
  fetchMock.get(
    `path:/api/ee/transforms-python/library/${library.path}`,
    library,
  );
}
