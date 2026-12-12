import type {
  ActionTest,
  ActionTestId,
  CreateActionTestRequest,
  ListActionTestsRequest,
  RunActionTestResponse,
  UpdateActionTestRequest,
} from "metabase-types/api";

import { EnterpriseApi } from "./api";
import {
  idTag,
  invalidateTags,
  listTag,
  provideActionTestListTags,
  provideActionTestTags,
} from "./tags";

export const actionTestApi = EnterpriseApi.injectEndpoints({
  endpoints: (builder) => ({
    listActionTests: builder.query<ActionTest[], ListActionTestsRequest>({
      query: (params) => ({
        method: "GET",
        url: "/api/ee/action-test",
        params,
      }),
      providesTags: (tests = []) => provideActionTestListTags(tests),
    }),
    getActionTest: builder.query<ActionTest, ActionTestId>({
      query: (id) => ({
        method: "GET",
        url: `/api/ee/action-test/${id}`,
      }),
      providesTags: (test) => (test ? provideActionTestTags(test) : []),
    }),
    runActionTest: builder.mutation<RunActionTestResponse, ActionTestId>({
      query: (id) => ({
        method: "POST",
        url: `/api/ee/action-test/${id}/run`,
      }),
      invalidatesTags: (_, _error, id) => [
        listTag("action-test"),
        idTag("action-test", id),
        listTag("data-test-run"),
      ],
    }),
    createActionTest: builder.mutation<ActionTest, CreateActionTestRequest>({
      query: (body) => ({
        method: "POST",
        url: "/api/ee/action-test",
        body,
      }),
      invalidatesTags: (_, error) =>
        invalidateTags(error, [listTag("action-test")]),
    }),
    updateActionTest: builder.mutation<ActionTest, UpdateActionTestRequest>({
      query: ({ id, ...body }) => ({
        method: "PUT",
        url: `/api/ee/action-test/${id}`,
        body,
      }),
      invalidatesTags: (_, error, { id }) =>
        invalidateTags(error, [
          listTag("action-test"),
          idTag("action-test", id),
        ]),
    }),
    deleteActionTest: builder.mutation<void, ActionTestId>({
      query: (id) => ({
        method: "DELETE",
        url: `/api/ee/action-test/${id}`,
      }),
      invalidatesTags: (_, error, id) =>
        invalidateTags(error, [
          listTag("action-test"),
          idTag("action-test", id),
        ]),
    }),
  }),
});

export const {
  useListActionTestsQuery,
  useGetActionTestQuery,
  useRunActionTestMutation,
  useCreateActionTestMutation,
  useUpdateActionTestMutation,
  useDeleteActionTestMutation,
} = actionTestApi;
