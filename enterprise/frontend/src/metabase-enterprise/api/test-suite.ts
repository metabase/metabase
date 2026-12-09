import type {
  CreateTestSuiteRequest,
  GetTestSuiteRunRequest,
  ListTestSuiteRunsRequest,
  ListTestSuiteRunsResponse,
  RunTestSuiteResponse,
  TestSuite,
  TestSuiteId,
  TestSuiteRun,
  UpdateTestSuiteRequest,
} from "metabase-types/api";

import { EnterpriseApi } from "./api";
import {
  idTag,
  listTag,
  provideTestSuiteListTags,
  provideTestSuiteTags,
  tag,
} from "./tags";

export const testSuiteApi = EnterpriseApi.injectEndpoints({
  endpoints: (builder) => ({
    listTestSuites: builder.query<TestSuite[], void>({
      query: () => ({
        method: "GET",
        url: "/api/ee/test-suite",
      }),
      providesTags: (suites = []) => provideTestSuiteListTags(suites),
    }),
    getTestSuite: builder.query<TestSuite, TestSuiteId>({
      query: (id) => ({
        method: "GET",
        url: `/api/ee/test-suite/${id}`,
      }),
      providesTags: (suite) => (suite ? provideTestSuiteTags(suite) : []),
    }),
    createTestSuite: builder.mutation<TestSuite, CreateTestSuiteRequest>({
      query: (body) => ({
        method: "POST",
        url: "/api/ee/test-suite",
        body,
      }),
      invalidatesTags: () => [listTag("test-suite")],
    }),
    updateTestSuite: builder.mutation<TestSuite, UpdateTestSuiteRequest>({
      query: ({ id, ...body }) => ({
        method: "PUT",
        url: `/api/ee/test-suite/${id}`,
        body,
      }),
      invalidatesTags: (_, _error, { id }) => [
        listTag("test-suite"),
        idTag("test-suite", id),
      ],
    }),
    deleteTestSuite: builder.mutation<void, TestSuiteId>({
      query: (id) => ({
        method: "DELETE",
        url: `/api/ee/test-suite/${id}`,
      }),
      invalidatesTags: (_, _error, id) => [
        listTag("test-suite"),
        idTag("test-suite", id),
      ],
    }),
    runTestSuite: builder.mutation<RunTestSuiteResponse, TestSuiteId>({
      query: (id) => ({
        method: "POST",
        url: `/api/ee/test-suite/${id}/run`,
      }),
      invalidatesTags: (_, _error, id) => [
        listTag("test-suite"),
        idTag("test-suite", id),
        idTag("test-suite-run", id),
        tag("transform-test"),
        tag("card-test"),
        tag("segment-test"),
        tag("action-test"),
        tag("measure-test"),
        listTag("data-test-run"),
      ],
    }),
    listTestSuiteRuns: builder.query<
      ListTestSuiteRunsResponse,
      ListTestSuiteRunsRequest
    >({
      query: ({ id, ...params }) => ({
        method: "GET",
        url: `/api/ee/test-suite/${id}/runs`,
        params,
      }),
      providesTags: (_, _error, { id }) => [idTag("test-suite-run", id)],
    }),
    getTestSuiteRun: builder.query<TestSuiteRun, GetTestSuiteRunRequest>({
      query: ({ id, runId }) => ({
        method: "GET",
        url: `/api/ee/test-suite/${id}/runs/${runId}`,
      }),
      providesTags: (_, _error, { id }) => [idTag("test-suite-run", id)],
    }),
  }),
});

export const {
  useListTestSuitesQuery,
  useGetTestSuiteQuery,
  useCreateTestSuiteMutation,
  useUpdateTestSuiteMutation,
  useDeleteTestSuiteMutation,
  useRunTestSuiteMutation,
  useListTestSuiteRunsQuery,
  useGetTestSuiteRunQuery,
} = testSuiteApi;
