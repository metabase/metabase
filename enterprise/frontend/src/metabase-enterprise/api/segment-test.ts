import type {
  CreateSegmentTestRequest,
  ListSegmentTestsRequest,
  RunSegmentTestResponse,
  SegmentTest,
  SegmentTestId,
  UpdateSegmentTestRequest,
} from "metabase-types/api";

import { EnterpriseApi } from "./api";
import {
  idTag,
  invalidateTags,
  listTag,
  provideSegmentTestListTags,
  provideSegmentTestTags,
} from "./tags";

export const segmentTestApi = EnterpriseApi.injectEndpoints({
  endpoints: (builder) => ({
    listSegmentTests: builder.query<SegmentTest[], ListSegmentTestsRequest>({
      query: (params) => ({
        method: "GET",
        url: "/api/ee/segment-test",
        params,
      }),
      providesTags: (tests = []) => provideSegmentTestListTags(tests),
    }),
    getSegmentTest: builder.query<SegmentTest, SegmentTestId>({
      query: (id) => ({
        method: "GET",
        url: `/api/ee/segment-test/${id}`,
      }),
      providesTags: (test) => (test ? provideSegmentTestTags(test) : []),
    }),
    runSegmentTest: builder.mutation<RunSegmentTestResponse, SegmentTestId>({
      query: (id) => ({
        method: "POST",
        url: `/api/ee/segment-test/${id}/run`,
      }),
      invalidatesTags: (_, _error, id) => [
        listTag("segment-test"),
        idTag("segment-test", id),
        listTag("data-test-run"),
      ],
    }),
    createSegmentTest: builder.mutation<SegmentTest, CreateSegmentTestRequest>({
      query: (body) => ({
        method: "POST",
        url: "/api/ee/segment-test",
        body,
      }),
      invalidatesTags: (_, error) =>
        invalidateTags(error, [listTag("segment-test")]),
    }),
    updateSegmentTest: builder.mutation<SegmentTest, UpdateSegmentTestRequest>({
      query: ({ id, ...body }) => ({
        method: "PUT",
        url: `/api/ee/segment-test/${id}`,
        body,
      }),
      invalidatesTags: (_, error, { id }) =>
        invalidateTags(error, [
          listTag("segment-test"),
          idTag("segment-test", id),
        ]),
    }),
    deleteSegmentTest: builder.mutation<void, SegmentTestId>({
      query: (id) => ({
        method: "DELETE",
        url: `/api/ee/segment-test/${id}`,
      }),
      invalidatesTags: (_, error, id) =>
        invalidateTags(error, [
          listTag("segment-test"),
          idTag("segment-test", id),
        ]),
    }),
  }),
});

export const {
  useListSegmentTestsQuery,
  useGetSegmentTestQuery,
  useRunSegmentTestMutation,
  useCreateSegmentTestMutation,
  useUpdateSegmentTestMutation,
  useDeleteSegmentTestMutation,
} = segmentTestApi;
