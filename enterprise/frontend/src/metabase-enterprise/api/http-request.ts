import type {
  CreateHttpRequestEnvRequest,
  CreateHttpRequestSecretRequest,
  HttpRequestEnv,
  HttpRequestSecret,
  StoredHttpRequestEnv,
  StoredHttpRequestSecret,
  UpdateHttpRequestEnvRequest,
  UpdateHttpRequestSecretRequest,
} from "metabase-types/api";

import { EnterpriseApi } from "./api";
import {
  idTag,
  invalidateTags,
  listTag,
  provideHttpRequestItemListTags,
} from "./tags";

type EnterpriseEndpointBuilder = Parameters<
  Parameters<typeof EnterpriseApi.injectEndpoints>[0]["endpoints"]
>[0];

type HttpRequestItemTypes = {
  secret: {
    item: HttpRequestSecret;
    stored: StoredHttpRequestSecret;
    create: CreateHttpRequestSecretRequest;
    update: UpdateHttpRequestSecretRequest;
  };
  env: {
    item: HttpRequestEnv;
    stored: StoredHttpRequestEnv;
    create: CreateHttpRequestEnvRequest;
    update: UpdateHttpRequestEnvRequest;
  };
};

// A write can make the actions that use the item ready, or not, so the action list goes too.
const getItemChangeTags = (
  type: "http-request-secret" | "http-request-env",
  id?: number,
) => [
  listTag(type),
  ...(id === undefined ? [] : [idTag(type, id)]),
  listTag("action"),
];

function getItemEndpoints<K extends keyof HttpRequestItemTypes>(
  builder: EnterpriseEndpointBuilder,
  kind: K,
) {
  type Types = HttpRequestItemTypes[K];
  const type: `http-request-${K}` = `http-request-${kind}`;
  const url = `/api/ee/http-request/${kind}`;

  return {
    list: builder.query<Types["item"][], void>({
      query: () => ({ method: "GET", url }),
      providesTags: (items = []) => provideHttpRequestItemListTags(type, items),
    }),
    create: builder.mutation<Types["stored"], Types["create"]>({
      query: (body) => ({ method: "POST", url, body }),
      invalidatesTags: (_item, error) =>
        invalidateTags(error, getItemChangeTags(type)),
    }),
    update: builder.mutation<Types["stored"], Types["update"]>({
      query: ({ id, ...body }) => ({
        method: "PUT",
        url: `${url}/${id}`,
        body,
      }),
      invalidatesTags: (_item, error, { id }) =>
        invalidateTags(error, getItemChangeTags(type, id)),
    }),
    delete: builder.mutation<void, Types["update"]["id"]>({
      query: (id) => ({ method: "DELETE", url: `${url}/${id}` }),
      invalidatesTags: (_result, error, id) =>
        invalidateTags(error, getItemChangeTags(type, id)),
    }),
  };
}

export const httpRequestApi = EnterpriseApi.injectEndpoints({
  endpoints: (builder) => {
    const secret = getItemEndpoints(builder, "secret");
    const env = getItemEndpoints(builder, "env");
    return {
      listHttpRequestSecrets: secret.list,
      createHttpRequestSecret: secret.create,
      updateHttpRequestSecret: secret.update,
      deleteHttpRequestSecret: secret.delete,
      listHttpRequestEnvs: env.list,
      createHttpRequestEnv: env.create,
      updateHttpRequestEnv: env.update,
      deleteHttpRequestEnv: env.delete,
    };
  },
});

export const {
  useListHttpRequestSecretsQuery,
  useCreateHttpRequestSecretMutation,
  useUpdateHttpRequestSecretMutation,
  useDeleteHttpRequestSecretMutation,
  useListHttpRequestEnvsQuery,
  useCreateHttpRequestEnvMutation,
  useUpdateHttpRequestEnvMutation,
  useDeleteHttpRequestEnvMutation,
} = httpRequestApi;
