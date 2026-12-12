import type {
  CreateMeasureTestRequest,
  ListMeasureTestsRequest,
  MeasureTest,
  MeasureTestId,
  RunMeasureTestResponse,
  UpdateMeasureTestRequest,
} from "metabase-types/api";

import { EnterpriseApi } from "./api";
import {
  idTag,
  invalidateTags,
  listTag,
  provideMeasureTestListTags,
  provideMeasureTestTags,
} from "./tags";

export const measureTestApi = EnterpriseApi.injectEndpoints({
  endpoints: (builder) => ({
    listMeasureTests: builder.query<MeasureTest[], ListMeasureTestsRequest>({
      query: (params) => ({
        method: "GET",
        url: "/api/ee/measure-test",
        params,
      }),
      providesTags: (tests = []) => provideMeasureTestListTags(tests),
    }),
    getMeasureTest: builder.query<MeasureTest, MeasureTestId>({
      query: (id) => ({
        method: "GET",
        url: `/api/ee/measure-test/${id}`,
      }),
      providesTags: (test) => (test ? provideMeasureTestTags(test) : []),
    }),
    runMeasureTest: builder.mutation<RunMeasureTestResponse, MeasureTestId>({
      query: (id) => ({
        method: "POST",
        url: `/api/ee/measure-test/${id}/run`,
      }),
      invalidatesTags: (_, _error, id) => [
        listTag("measure-test"),
        idTag("measure-test", id),
        listTag("data-test-run"),
      ],
    }),
    createMeasureTest: builder.mutation<MeasureTest, CreateMeasureTestRequest>({
      query: (body) => ({
        method: "POST",
        url: "/api/ee/measure-test",
        body,
      }),
      invalidatesTags: (_, error) =>
        invalidateTags(error, [listTag("measure-test")]),
    }),
    updateMeasureTest: builder.mutation<MeasureTest, UpdateMeasureTestRequest>({
      query: ({ id, ...body }) => ({
        method: "PUT",
        url: `/api/ee/measure-test/${id}`,
        body,
      }),
      invalidatesTags: (_, error, { id }) =>
        invalidateTags(error, [
          listTag("measure-test"),
          idTag("measure-test", id),
        ]),
    }),
    deleteMeasureTest: builder.mutation<void, MeasureTestId>({
      query: (id) => ({
        method: "DELETE",
        url: `/api/ee/measure-test/${id}`,
      }),
      invalidatesTags: (_, error, id) =>
        invalidateTags(error, [
          listTag("measure-test"),
          idTag("measure-test", id),
        ]),
    }),
  }),
});

export const {
  useListMeasureTestsQuery,
  useGetMeasureTestQuery,
  useRunMeasureTestMutation,
  useCreateMeasureTestMutation,
  useUpdateMeasureTestMutation,
  useDeleteMeasureTestMutation,
} = measureTestApi;
