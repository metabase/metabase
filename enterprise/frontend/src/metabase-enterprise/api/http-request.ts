import type {
  HttpRequestItemKey,
  HttpRequestSecret,
  HttpRequestVariable,
  HttpService,
  HttpServiceId,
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

const httpRequestApi = EnterpriseApi.injectEndpoints({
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
  useDeleteHttpRequestSecretMutation,
  useListHttpRequestVariablesQuery,
  useDeleteHttpRequestVariableMutation,
} = httpRequestApi;
