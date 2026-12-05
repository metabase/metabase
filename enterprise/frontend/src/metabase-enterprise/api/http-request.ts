import type {
  CreateHttpRequestEnvRequest,
  CreateHttpRequestSecretRequest,
  HttpRequestEnv,
  HttpRequestEnvId,
  HttpRequestSecret,
  HttpRequestSecretId,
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

// A write can make the actions that use the item ready, or not, so the action list goes too.
const getItemChangeTags = (
  type: "http-request-secret" | "http-request-env",
  id?: number,
) => [
  listTag(type),
  ...(id === undefined ? [] : [idTag(type, id)]),
  listTag("action"),
];

export const httpRequestApi = EnterpriseApi.injectEndpoints({
  endpoints: (builder) => ({
    listHttpRequestSecrets: builder.query<HttpRequestSecret[], void>({
      query: () => ({
        method: "GET",
        url: "/api/ee/http-request/secret",
      }),
      providesTags: (secrets = []) =>
        provideHttpRequestItemListTags("http-request-secret", secrets),
    }),
    createHttpRequestSecret: builder.mutation<
      StoredHttpRequestSecret,
      CreateHttpRequestSecretRequest
    >({
      query: (body) => ({
        method: "POST",
        url: "/api/ee/http-request/secret",
        body,
      }),
      invalidatesTags: (_secret, error) =>
        invalidateTags(error, getItemChangeTags("http-request-secret")),
    }),
    updateHttpRequestSecret: builder.mutation<
      StoredHttpRequestSecret,
      UpdateHttpRequestSecretRequest
    >({
      query: ({ id, ...body }) => ({
        method: "PUT",
        url: `/api/ee/http-request/secret/${id}`,
        body,
      }),
      invalidatesTags: (_secret, error, { id }) =>
        invalidateTags(error, getItemChangeTags("http-request-secret", id)),
    }),
    deleteHttpRequestSecret: builder.mutation<void, HttpRequestSecretId>({
      query: (id) => ({
        method: "DELETE",
        url: `/api/ee/http-request/secret/${id}`,
      }),
      invalidatesTags: (_result, error, id) =>
        invalidateTags(error, getItemChangeTags("http-request-secret", id)),
    }),
    listHttpRequestEnvs: builder.query<HttpRequestEnv[], void>({
      query: () => ({
        method: "GET",
        url: "/api/ee/http-request/env",
      }),
      providesTags: (envs = []) =>
        provideHttpRequestItemListTags("http-request-env", envs),
    }),
    createHttpRequestEnv: builder.mutation<
      StoredHttpRequestEnv,
      CreateHttpRequestEnvRequest
    >({
      query: (body) => ({
        method: "POST",
        url: "/api/ee/http-request/env",
        body,
      }),
      invalidatesTags: (_env, error) =>
        invalidateTags(error, getItemChangeTags("http-request-env")),
    }),
    updateHttpRequestEnv: builder.mutation<
      StoredHttpRequestEnv,
      UpdateHttpRequestEnvRequest
    >({
      query: ({ id, ...body }) => ({
        method: "PUT",
        url: `/api/ee/http-request/env/${id}`,
        body,
      }),
      invalidatesTags: (_env, error, { id }) =>
        invalidateTags(error, getItemChangeTags("http-request-env", id)),
    }),
    deleteHttpRequestEnv: builder.mutation<void, HttpRequestEnvId>({
      query: (id) => ({
        method: "DELETE",
        url: `/api/ee/http-request/env/${id}`,
      }),
      invalidatesTags: (_result, error, id) =>
        invalidateTags(error, getItemChangeTags("http-request-env", id)),
    }),
  }),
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
