import { handleLoadedByEntityId } from "metabase/api/utils/lifecycle";
import type {
  BaseEntityId,
  CreateTransformTestRequest,
  ListTransformTestsRequest,
  RunTransformTestResponse,
  TransformTest,
  TransformTestId,
  UpdateTransformTestRequest,
} from "metabase-types/api";

import { EnterpriseApi } from "./api";
import {
  idTag,
  invalidateTags,
  listTag,
  provideTransformTestListTags,
  provideTransformTestTags,
} from "./tags";

export const transformTestApi = EnterpriseApi.injectEndpoints({
  endpoints: (builder) => ({
    listTransformTests: builder.query<
      TransformTest[],
      ListTransformTestsRequest
    >({
      query: (params) => ({
        method: "GET",
        url: "/api/ee/transform-test",
        params,
      }),
      providesTags: (tests = []) => provideTransformTestListTags(tests),
    }),
    getTransformTest: builder.query<
      TransformTest,
      TransformTestId | BaseEntityId
    >({
      query: (id) => ({
        method: "GET",
        url: `/api/ee/transform-test/${id}`,
      }),
      providesTags: (test) => (test ? provideTransformTestTags(test) : []),
      onQueryStarted: (id, { dispatch, queryFulfilled }) =>
        handleLoadedByEntityId(id, queryFulfilled, (test) =>
          dispatch(
            transformTestApi.util.upsertQueryEntries([
              { endpointName: "getTransformTest", arg: test.id, value: test },
            ]),
          ),
        ),
    }),
    runTransformTest: builder.mutation<
      RunTransformTestResponse,
      TransformTestId
    >({
      query: (id) => ({
        method: "POST",
        url: `/api/ee/transform-test/${id}/run`,
      }),
      invalidatesTags: (_, _error, id) => [
        listTag("transform-test"),
        idTag("transform-test", id),
        listTag("data-test-run"),
      ],
    }),
    createTransformTest: builder.mutation<
      TransformTest,
      CreateTransformTestRequest
    >({
      query: (body) => ({
        method: "POST",
        url: "/api/ee/transform-test",
        body,
      }),
      invalidatesTags: (_, error) =>
        invalidateTags(error, [listTag("transform-test")]),
    }),
    updateTransformTest: builder.mutation<
      TransformTest,
      UpdateTransformTestRequest
    >({
      query: ({ id, ...body }) => ({
        method: "PUT",
        url: `/api/ee/transform-test/${id}`,
        body,
      }),
      invalidatesTags: (_, error, { id }) =>
        invalidateTags(error, [
          listTag("transform-test"),
          idTag("transform-test", id),
        ]),
    }),
    deleteTransformTest: builder.mutation<void, TransformTestId>({
      query: (id) => ({
        method: "DELETE",
        url: `/api/ee/transform-test/${id}`,
      }),
      invalidatesTags: (_, error, id) =>
        invalidateTags(error, [
          listTag("transform-test"),
          idTag("transform-test", id),
        ]),
    }),
  }),
});

export const {
  useListTransformTestsQuery,
  useGetTransformTestQuery,
  useLazyGetTransformTestQuery,
  useRunTransformTestMutation,
  useCreateTransformTestMutation,
  useUpdateTransformTestMutation,
  useDeleteTransformTestMutation,
} = transformTestApi;
