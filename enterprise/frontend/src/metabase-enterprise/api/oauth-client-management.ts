import type {
  OAuthClientListParams,
  OAuthClientListResponse,
} from "metabase-types/api";

import { EnterpriseApi } from "./api";
import { provideOAuthClientListTags } from "./tags";

export const oauthClientManagementApi = EnterpriseApi.injectEndpoints({
  endpoints: (builder) => ({
    listOAuthClients: builder.query<
      OAuthClientListResponse,
      OAuthClientListParams
    >({
      query: (params) => ({
        method: "GET",
        url: "/api/ee/oauth-client-management",
        params,
      }),
      providesTags: (response) =>
        response ? provideOAuthClientListTags(response.data) : [],
    }),
  }),
});

export const { useListOAuthClientsQuery, useLazyListOAuthClientsQuery } =
  oauthClientManagementApi;
