import type {
  CardTest,
  CardTestId,
  CreateCardTestRequest,
  ListCardTestsRequest,
  RunCardTestResponse,
  UpdateCardTestRequest,
} from "metabase-types/api";

import { EnterpriseApi } from "./api";
import {
  idTag,
  invalidateTags,
  listTag,
  provideCardTestListTags,
  provideCardTestTags,
} from "./tags";

export const cardTestApi = EnterpriseApi.injectEndpoints({
  endpoints: (builder) => ({
    listCardTests: builder.query<CardTest[], ListCardTestsRequest>({
      query: (params) => ({
        method: "GET",
        url: "/api/ee/card-test",
        params,
      }),
      providesTags: (tests = []) => provideCardTestListTags(tests),
    }),
    getCardTest: builder.query<CardTest, CardTestId>({
      query: (id) => ({
        method: "GET",
        url: `/api/ee/card-test/${id}`,
      }),
      providesTags: (test) => (test ? provideCardTestTags(test) : []),
    }),
    runCardTest: builder.mutation<RunCardTestResponse, CardTestId>({
      query: (id) => ({
        method: "POST",
        url: `/api/ee/card-test/${id}/run`,
      }),
      invalidatesTags: (_, _error, id) => [
        listTag("card-test"),
        idTag("card-test", id),
        listTag("data-test-run"),
      ],
    }),
    createCardTest: builder.mutation<CardTest, CreateCardTestRequest>({
      query: (body) => ({
        method: "POST",
        url: "/api/ee/card-test",
        body,
      }),
      invalidatesTags: (_, error) =>
        invalidateTags(error, [listTag("card-test")]),
    }),
    updateCardTest: builder.mutation<CardTest, UpdateCardTestRequest>({
      query: ({ id, ...body }) => ({
        method: "PUT",
        url: `/api/ee/card-test/${id}`,
        body,
      }),
      invalidatesTags: (_, error, { id }) =>
        invalidateTags(error, [listTag("card-test"), idTag("card-test", id)]),
    }),
    deleteCardTest: builder.mutation<void, CardTestId>({
      query: (id) => ({
        method: "DELETE",
        url: `/api/ee/card-test/${id}`,
      }),
      invalidatesTags: (_, error, id) =>
        invalidateTags(error, [listTag("card-test"), idTag("card-test", id)]),
    }),
  }),
});

export const {
  useListCardTestsQuery,
  useGetCardTestQuery,
  useRunCardTestMutation,
  useCreateCardTestMutation,
  useUpdateCardTestMutation,
  useDeleteCardTestMutation,
} = cardTestApi;
