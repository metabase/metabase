import type {
  ActionTestResult,
  TestHttpActionRequest,
} from "metabase-types/api";

import { EnterpriseApi } from "./api";

export const httpActionApi = EnterpriseApi.injectEndpoints({
  endpoints: (builder) => ({
    testAction: builder.mutation<ActionTestResult, TestHttpActionRequest>({
      query: (body) => ({
        method: "POST",
        url: "/api/ee/http-action/test",
        body,
      }),
    }),
  }),
});

export const { useTestActionMutation } = httpActionApi;
