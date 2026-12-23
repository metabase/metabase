import type {
  ActionTestResult,
  TestHttpActionRequest,
  WritebackActionId,
} from "metabase-types/api";

import { EnterpriseApi } from "./api";
import { idTag, invalidateTags } from "./tags";

export const httpActionApi = EnterpriseApi.injectEndpoints({
  endpoints: (builder) => ({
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

export const { useInvalidateHttpActionCacheMutation, useTestActionMutation } =
  httpActionApi;
