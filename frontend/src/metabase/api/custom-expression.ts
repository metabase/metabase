import type {
  GenerateCustomExpressionRequest,
  GenerateCustomExpressionResponse,
} from "metabase-types/api";

import { Api } from "./api";

export const customExpressionApi = Api.injectEndpoints({
  endpoints: (builder) => ({
    generateCustomExpression: builder.mutation<
      GenerateCustomExpressionResponse,
      GenerateCustomExpressionRequest
    >({
      query: (body) => ({
        method: "POST",
        url: "/api/custom-expression/generate",
        body,
      }),
      extraOptions: { retry: false },
    }),
  }),
});

export const { useGenerateCustomExpressionMutation } = customExpressionApi;
