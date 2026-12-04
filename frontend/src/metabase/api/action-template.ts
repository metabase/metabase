import type { ActionProvider } from "metabase-types/api";

import { Api } from "./api";

export const actionTemplateApi = Api.injectEndpoints({
  endpoints: (builder) => ({
    listActionProviders: builder.query<ActionProvider[], void>({
      query: () => ({
        method: "GET",
        url: "/api/action/template",
      }),
    }),
  }),
});

export const { useListActionProvidersQuery } = actionTemplateApi;
