import type {
  ActionTestResult,
  HttpAction,
  TestHttpActionRequest,
} from "metabase-types/api";

import { EnterpriseApi } from "./api";
import { idTag, listTag } from "./tags";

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
    testAction: builder.mutation<ActionTestResult, TestHttpActionRequest>({
      query: (body) => ({
        method: "POST",
        url: "/api/ee/http-action/test",
        body,
      }),
    }),
  }),
});

export const { useListHttpActionsQuery, useTestActionMutation } = httpActionApi;
