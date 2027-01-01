import type {
  OAuthClientDetail,
  OAuthClientId,
  OAuthClientListParams,
  OAuthClientListResponse,
} from "metabase-types/api";

import { EnterpriseApi } from "./api";
import { provideOAuthClientListTags, provideOAuthClientTags } from "./tags";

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

    getOAuthClient: builder.query<OAuthClientDetail, OAuthClientId>({
      query: (clientId) => ({
        method: "GET",
        url: `/api/ee/oauth-client-management/${encodeURIComponent(clientId)}`,
      }),
      providesTags: (client) => (client ? provideOAuthClientTags(client) : []),
    }),
  }),
});

export const {
  useListOAuthClientsQuery,
  useLazyListOAuthClientsQuery,
  useGetOAuthClientQuery,
} = oauthClientManagementApi;
