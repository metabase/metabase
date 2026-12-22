import type {
  AskAiFiltersRequest,
  AskAiFiltersResponse,
} from "metabase-types/api";

import { Api } from "./api";

export const filterBarApi = Api.injectEndpoints({
  endpoints: (builder) => ({
    askAiFilters: builder.mutation<AskAiFiltersResponse, AskAiFiltersRequest>({
      query: (body) => ({
        method: "POST",
        url: "/api/filter-bar/ask-ai",
        body,
      }),
      extraOptions: { retry: false },
    }),
  }),
});

export const { useAskAiFiltersMutation } = filterBarApi;
