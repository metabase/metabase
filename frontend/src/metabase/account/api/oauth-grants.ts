import { Api } from "metabase/api";
import {
  idTag,
  invalidateTags,
  listTag,
  provideOAuthGrantListTags,
} from "metabase/api/tags";
import type { OAuthGrant, RevokeOAuthGrantResponse } from "metabase-types/api";

export const oauthGrantApi = Api.injectEndpoints({
  endpoints: (builder) => ({
    listOAuthGrants: builder.query<OAuthGrant[], void>({
      query: () => ({
        method: "GET",
        url: "/api/oauth/grants",
      }),
      providesTags: (grants) =>
        grants ? provideOAuthGrantListTags(grants) : [],
    }),
    revokeOAuthGrant: builder.mutation<
      RevokeOAuthGrantResponse,
      OAuthGrant["client_id"]
    >({
      query: (clientId) => ({
        method: "DELETE",
        url: `/api/oauth/grants/${encodeURIComponent(clientId)}`,
      }),
      invalidatesTags: (_response, error, clientId) =>
        invalidateTags(error, [
          listTag("oauth-grant"),
          idTag("oauth-grant", clientId),
          listTag("oauth-authorization"),
        ]),
    }),
  }),
});

export const { useListOAuthGrantsQuery, useRevokeOAuthGrantMutation } =
  oauthGrantApi;
