import type {
  ActionTestResult,
  HttpAction,
  TestHttpActionRequest,
  WritebackActionId,
} from "metabase-types/api";

import { EnterpriseApi } from "./api";
import { idTag, invalidateTags, listTag } from "./tags";

export const httpActionApi = EnterpriseApi.injectEndpoints({
  endpoints: (builder) => ({
    listHttpActions: builder.query<HttpAction[], void>({
      query: () => ({
        method: "GET",
        url: "/api/action",
        params: { type: "http_action" },
      }),
      providesTags: (actions = []) => [
        listTag("action"),
        ...actions.map((action) => idTag("action", action.id)),
      ],
    }),
    // the action's cache_invalidated_at changes
    invalidateHttpActionCache: builder.mutation<
      void,
      { id: WritebackActionId }
    >({
      query: ({ id }) => ({
        method: "POST",
        url: `/api/ee/http-action/${id}/cache/invalidate`,
      }),
      invalidatesTags: (_result, error, { id }) =>
        invalidateTags(error, [idTag("action", id)]),
    }),
    testAction: builder.mutation<ActionTestResult, TestHttpActionRequest>({
      query: (body) => ({
        method: "POST",
        url: "/api/ee/http-action/test",
        body,
      }),
    }),
  }),
});

export const {
  useListHttpActionsQuery,
  useInvalidateHttpActionCacheMutation,
  useTestActionMutation,
} = httpActionApi;
