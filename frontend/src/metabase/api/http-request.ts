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

import { Api } from "./api";
import { idTag, invalidateTags, listTag } from "./tags";

export const httpRequestApi = Api.injectEndpoints({
  endpoints: (builder) => ({
    listHttpRequestSecrets: builder.query<HttpRequestSecret[], void>({
      query: () => ({
        method: "GET",
        url: "/api/http-request/secret",
      }),
      providesTags: (secrets = []) => [
        listTag("http-request-secret"),
        ...secrets.flatMap((secret) =>
          secret.set ? [idTag("http-request-secret", secret.id)] : [],
        ),
      ],
    }),
    getHttpRequestSecret: builder.query<
      StoredHttpRequestSecret,
      HttpRequestSecretId
    >({
      query: (id) => ({
        method: "GET",
        url: `/api/http-request/secret/${id}`,
      }),
      providesTags: (_secret, _error, id) => [idTag("http-request-secret", id)],
    }),
    createHttpRequestSecret: builder.mutation<
      StoredHttpRequestSecret,
      CreateHttpRequestSecretRequest
    >({
      query: (body) => ({
        method: "POST",
        url: "/api/http-request/secret",
        body,
      }),
      // A secret that was not set can make the actions that use it ready.
      invalidatesTags: (_secret, error) =>
        invalidateTags(error, [
          listTag("http-request-secret"),
          listTag("action"),
        ]),
    }),
    updateHttpRequestSecret: builder.mutation<
      StoredHttpRequestSecret,
      UpdateHttpRequestSecretRequest
    >({
      query: ({ id, ...body }) => ({
        method: "PUT",
        url: `/api/http-request/secret/${id}`,
        body,
      }),
      invalidatesTags: (_secret, error, { id }) =>
        invalidateTags(error, [
          listTag("http-request-secret"),
          idTag("http-request-secret", id),
          listTag("action"),
        ]),
    }),
    deleteHttpRequestSecret: builder.mutation<void, HttpRequestSecretId>({
      query: (id) => ({
        method: "DELETE",
        url: `/api/http-request/secret/${id}`,
      }),
      invalidatesTags: (_result, error, id) =>
        invalidateTags(error, [
          listTag("http-request-secret"),
          idTag("http-request-secret", id),
          listTag("action"),
        ]),
    }),
    listHttpRequestEnvs: builder.query<HttpRequestEnv[], void>({
      query: () => ({
        method: "GET",
        url: "/api/http-request/env",
      }),
      providesTags: (envs = []) => [
        listTag("http-request-env"),
        ...envs.flatMap((env) =>
          env.set ? [idTag("http-request-env", env.id)] : [],
        ),
      ],
    }),
    getHttpRequestEnv: builder.query<StoredHttpRequestEnv, HttpRequestEnvId>({
      query: (id) => ({
        method: "GET",
        url: `/api/http-request/env/${id}`,
      }),
      providesTags: (_env, _error, id) => [idTag("http-request-env", id)],
    }),
    createHttpRequestEnv: builder.mutation<
      StoredHttpRequestEnv,
      CreateHttpRequestEnvRequest
    >({
      query: (body) => ({
        method: "POST",
        url: "/api/http-request/env",
        body,
      }),
      invalidatesTags: (_env, error) =>
        invalidateTags(error, [listTag("http-request-env"), listTag("action")]),
    }),
    updateHttpRequestEnv: builder.mutation<
      StoredHttpRequestEnv,
      UpdateHttpRequestEnvRequest
    >({
      query: ({ id, ...body }) => ({
        method: "PUT",
        url: `/api/http-request/env/${id}`,
        body,
      }),
      invalidatesTags: (_env, error, { id }) =>
        invalidateTags(error, [
          listTag("http-request-env"),
          idTag("http-request-env", id),
          listTag("action"),
        ]),
    }),
    deleteHttpRequestEnv: builder.mutation<void, HttpRequestEnvId>({
      query: (id) => ({
        method: "DELETE",
        url: `/api/http-request/env/${id}`,
      }),
      invalidatesTags: (_result, error, id) =>
        invalidateTags(error, [
          listTag("http-request-env"),
          idTag("http-request-env", id),
          listTag("action"),
        ]),
    }),
  }),
});

export const {
  useListHttpRequestSecretsQuery,
  useGetHttpRequestSecretQuery,
  useCreateHttpRequestSecretMutation,
  useUpdateHttpRequestSecretMutation,
  useDeleteHttpRequestSecretMutation,
  useListHttpRequestEnvsQuery,
  useGetHttpRequestEnvQuery,
  useCreateHttpRequestEnvMutation,
  useUpdateHttpRequestEnvMutation,
  useDeleteHttpRequestEnvMutation,
} = httpRequestApi;
