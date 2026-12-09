import type {
  GetTestSuiteRunRequest,
  ListTestSuiteRunsRequest,
  ListTestSuiteRunsResponse,
  RunTestSuiteResponse,
  TestSuite,
  TestSuiteId,
  TestSuiteRun,
} from "metabase-types/api";

import { EnterpriseApi } from "./api";
import {
  idTag,
  listTag,
  provideTestSuiteListTags,
  provideTestSuiteTags,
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
    runTestSuite: builder.mutation<RunTestSuiteResponse, TestSuiteId>({
      query: (id) => ({
        method: "POST",
        url: `/api/ee/test-suite/${id}/run`,
      }),
      invalidatesTags: (_, _error, id) => [
        listTag("test-suite"),
        idTag("test-suite", id),
        idTag("test-suite-run", id),
        listTag("transform-test"),
        listTag("card-test"),
        listTag("segment-test"),
        listTag("action-test"),
        listTag("measure-test"),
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
  useRunTestSuiteMutation,
  useListTestSuiteRunsQuery,
  useGetTestSuiteRunQuery,
} = testSuiteApi;
