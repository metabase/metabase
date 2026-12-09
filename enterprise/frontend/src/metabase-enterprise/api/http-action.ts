import type {
  ActionTestResult,
  DataStudioAction,
  GetActionRequest,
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
    // an action of any type, as the endpoint serves it to a superuser
    getDataAppAction: builder.query<DataStudioAction, GetActionRequest>({
      query: ({ id }) => ({
        method: "GET",
        url: `/api/action/${id}`,
      }),
      // a secret or variable write changes the status of an action, and invalidates the list
      providesTags: (action) => [
        listTag("action"),
        ...(action ? [idTag("action", action.id)] : []),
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
  useGetDataAppActionQuery,
  useInvalidateHttpActionCacheMutation,
  useTestActionMutation,
} = httpActionApi;
