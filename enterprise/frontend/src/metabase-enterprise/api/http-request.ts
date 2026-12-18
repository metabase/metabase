import type {
  CreateHttpRequestSecretRequest,
  CreateHttpRequestVariableRequest,
  HttpRequestItemKey,
  HttpRequestSecret,
  HttpRequestVariable,
  HttpService,
  HttpServiceId,
  StoredHttpRequestSecret,
  StoredHttpRequestVariable,
  UpdateHttpRequestSecretRequest,
  UpdateHttpRequestVariableRequest,
} from "metabase-types/api";

import { EnterpriseApi } from "./api";
import {
  idTag,
  invalidateTags,
  listTag,
  provideHttpRequestItemListTags,
  tag,
} from "./tags";

// A write can make the service and the actions that use the item ready, or not, so the services' lists and every
// action go too.
const getItemChangeTags = (
  type: "http-action-secret" | "http-action-variable",
  id?: number,
) => [
  listTag(type),
  ...(id === undefined ? [] : [idTag(type, id)]),
  listTag("http-action-service"),
  tag("action"),
];

export const httpRequestApi = EnterpriseApi.injectEndpoints({
  endpoints: (builder) => ({
    listHttpServices: builder.query<HttpService[], void>({
      query: () => ({ method: "GET", url: "/api/ee/http-service" }),
      providesTags: (services = []) => [
        listTag("http-action-service"),
        ...services.map((service) => idTag("http-action-service", service.id)),
      ],
    }),
    getHttpService: builder.query<HttpService, HttpServiceId>({
      query: (id) => ({ method: "GET", url: `/api/ee/http-service/${id}` }),
      // a secret or variable write changes the status of a service, and invalidates the list
      providesTags: (service) => [
        listTag("http-action-service"),
        ...(service ? [idTag("http-action-service", service.id)] : []),
      ],
    }),
    listHttpRequestSecrets: builder.query<HttpRequestSecret[], HttpServiceId>({
      query: (serviceId) => ({
        method: "GET",
        url: `/api/ee/http-service/${serviceId}/secret`,
      }),
      providesTags: (items = []) =>
        provideHttpRequestItemListTags("http-action-secret", items),
    }),
    getHttpRequestSecret: builder.query<
      StoredHttpRequestSecret,
      HttpRequestItemKey
    >({
      query: ({ serviceId, id }) => ({
        method: "GET",
        url: `/api/ee/http-service/${serviceId}/secret/${id}`,
      }),
      providesTags: (_item, _error, { id }) => [
        idTag("http-action-secret", id),
      ],
    }),
    createHttpRequestSecret: builder.mutation<
      StoredHttpRequestSecret,
      CreateHttpRequestSecretRequest
    >({
      query: ({ serviceId, ...body }) => ({
        method: "POST",
        url: `/api/ee/http-service/${serviceId}/secret`,
        body,
      }),
      invalidatesTags: (_item, error) =>
        invalidateTags(error, getItemChangeTags("http-action-secret")),
    }),
    updateHttpRequestSecret: builder.mutation<
      StoredHttpRequestSecret,
      UpdateHttpRequestSecretRequest
    >({
      query: ({ serviceId, id, ...body }) => ({
        method: "PUT",
        url: `/api/ee/http-service/${serviceId}/secret/${id}`,
        body,
      }),
      invalidatesTags: (_item, error, { id }) =>
        invalidateTags(error, getItemChangeTags("http-action-secret", id)),
    }),
    deleteHttpRequestSecret: builder.mutation<void, HttpRequestItemKey>({
      query: ({ serviceId, id }) => ({
        method: "DELETE",
        url: `/api/ee/http-service/${serviceId}/secret/${id}`,
      }),
      invalidatesTags: (_result, error, { id }) =>
        invalidateTags(error, getItemChangeTags("http-action-secret", id)),
    }),
    listHttpRequestVariables: builder.query<
      HttpRequestVariable[],
      HttpServiceId
    >({
      query: (serviceId) => ({
        method: "GET",
        url: `/api/ee/http-service/${serviceId}/variable`,
      }),
      providesTags: (items = []) =>
        provideHttpRequestItemListTags("http-action-variable", items),
    }),
    getHttpRequestVariable: builder.query<
      StoredHttpRequestVariable,
      HttpRequestItemKey
    >({
      query: ({ serviceId, id }) => ({
        method: "GET",
        url: `/api/ee/http-service/${serviceId}/variable/${id}`,
      }),
      providesTags: (_item, _error, { id }) => [
        idTag("http-action-variable", id),
      ],
    }),
    createHttpRequestVariable: builder.mutation<
      StoredHttpRequestVariable,
      CreateHttpRequestVariableRequest
    >({
      query: ({ serviceId, ...body }) => ({
        method: "POST",
        url: `/api/ee/http-service/${serviceId}/variable`,
        body,
      }),
      invalidatesTags: (_item, error) =>
        invalidateTags(error, getItemChangeTags("http-action-variable")),
    }),
    updateHttpRequestVariable: builder.mutation<
      StoredHttpRequestVariable,
      UpdateHttpRequestVariableRequest
    >({
      query: ({ serviceId, id, ...body }) => ({
        method: "PUT",
        url: `/api/ee/http-service/${serviceId}/variable/${id}`,
        body,
      }),
      invalidatesTags: (_item, error, { id }) =>
        invalidateTags(error, getItemChangeTags("http-action-variable", id)),
    }),
    deleteHttpRequestVariable: builder.mutation<void, HttpRequestItemKey>({
      query: ({ serviceId, id }) => ({
        method: "DELETE",
        url: `/api/ee/http-service/${serviceId}/variable/${id}`,
      }),
      invalidatesTags: (_result, error, { id }) =>
        invalidateTags(error, getItemChangeTags("http-action-variable", id)),
    }),
  }),
});

export const {
  useListHttpServicesQuery,
  useGetHttpServiceQuery,
  useListHttpRequestSecretsQuery,
  useGetHttpRequestSecretQuery,
  useCreateHttpRequestSecretMutation,
  useUpdateHttpRequestSecretMutation,
  useDeleteHttpRequestSecretMutation,
  useListHttpRequestVariablesQuery,
  useGetHttpRequestVariableQuery,
  useCreateHttpRequestVariableMutation,
  useUpdateHttpRequestVariableMutation,
  useDeleteHttpRequestVariableMutation,
} = httpRequestApi;
