import { Api } from "metabase/api";
import {
  idTag,
  invalidateTags,
  listTag,
  provideApiKeyListTags,
} from "metabase/api/tags";
import type {
  ApiKey,
  ApiKeyId,
  CreateApiKeyRequest,
  CreateApiKeyResponse,
  PauseAllApiKeysResponse,
  PauseApiKeyResponse,
  RegenerateApiKeyResponse,
  ResumeApiKeyResponse,
  UpdateApiKeyRequest,
  UpdateApiKeyResponse,
} from "metabase-types/api/admin";

export const apiKeyApi = Api.injectEndpoints({
  endpoints: (builder) => ({
    listApiKeys: builder.query<ApiKey[], void>({
      query: () => `/api/api-key`,
      providesTags: (apiKeys = []) => provideApiKeyListTags(apiKeys),
    }),
    countApiKeys: builder.query<number, void>({
      query: () => `/api/api-key/count`,
      providesTags: provideApiKeyListTags([]),
    }),
    createApiKey: builder.mutation<CreateApiKeyResponse, CreateApiKeyRequest>({
      query: (body) => ({
        method: "POST",
        url: `/api/api-key`,
        body,
      }),
      invalidatesTags: (_, error) =>
        invalidateTags(error, [listTag("api-key")]),
    }),
    updateApiKey: builder.mutation<UpdateApiKeyResponse, UpdateApiKeyRequest>({
      query: ({ id, ...body }) => ({
        method: "PUT",
        url: `/api/api-key/${id}`,
        body,
      }),
      invalidatesTags: (_, error, { id }) =>
        invalidateTags(error, [listTag("api-key"), idTag("api-key", id)]),
    }),
    deleteApiKey: builder.mutation<void, ApiKeyId>({
      query: (id) => ({ method: "DELETE", url: `/api/api-key/${id}` }),
      invalidatesTags: (_, error, id) =>
        invalidateTags(error, [listTag("api-key"), idTag("api-key", id)]),
    }),
    pauseApiKey: builder.mutation<PauseApiKeyResponse, ApiKeyId>({
      query: (id) => ({ method: "PUT", url: `/api/api-key/${id}/pause` }),
      invalidatesTags: (_, error, id) =>
        invalidateTags(error, [listTag("api-key"), idTag("api-key", id)]),
    }),
    pauseAllApiKeys: builder.mutation<PauseAllApiKeysResponse, void>({
      query: () => ({ method: "POST", url: `/api/api-key/pause-all` }),
      invalidatesTags: (_, error) =>
        invalidateTags(error, [listTag("api-key")]),
    }),
    resumeApiKey: builder.mutation<ResumeApiKeyResponse, ApiKeyId>({
      query: (id) => ({ method: "PUT", url: `/api/api-key/${id}/resume` }),
      invalidatesTags: (_, error, id) =>
        invalidateTags(error, [listTag("api-key"), idTag("api-key", id)]),
    }),
    regenerateApiKey: builder.mutation<RegenerateApiKeyResponse, ApiKeyId>({
      query: (id) => ({ method: "PUT", url: `/api/api-key/${id}/regenerate` }),
      invalidatesTags: (_, error, id) =>
        invalidateTags(error, [listTag("api-key"), idTag("api-key", id)]),
    }),
  }),
});

export const {
  useListApiKeysQuery,
  useCountApiKeysQuery,
  useCreateApiKeyMutation,
  useRegenerateApiKeyMutation,
  useUpdateApiKeyMutation,
  useDeleteApiKeyMutation,
  usePauseAllApiKeysMutation,
  usePauseApiKeyMutation,
  useResumeApiKeyMutation,
} = apiKeyApi;
