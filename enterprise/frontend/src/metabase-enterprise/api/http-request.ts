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
  variable: {
    item: HttpRequestVariable;
    stored: StoredHttpRequestVariable;
    create: CreateHttpRequestVariableRequest;
    update: UpdateHttpRequestVariableRequest;
  };
};

// A write can make the service and the actions that use the item ready, or not, so their lists go too.
const getItemChangeTags = (
  type: "http-action-secret" | "http-action-variable",
  id?: number,
) => [
  listTag(type),
  ...(id === undefined ? [] : [idTag(type, id)]),
  listTag("http-action-service"),
  listTag("action"),
];

const serviceUrl = (id: HttpServiceId) => `/api/ee/http-service/${id}`;

function getItemEndpoints<K extends keyof HttpRequestItemTypes>(
  builder: EnterpriseEndpointBuilder,
  kind: K,
) {
  type Types = HttpRequestItemTypes[K];
  const type: `http-action-${K}` = `http-action-${kind}`;
  const url = (serviceId: HttpServiceId) => `${serviceUrl(serviceId)}/${kind}`;

  return {
    list: builder.query<Types["item"][], HttpServiceId>({
      query: (serviceId) => ({ method: "GET", url: url(serviceId) }),
      providesTags: (items = []) => provideHttpRequestItemListTags(type, items),
    }),
    get: builder.query<Types["stored"], HttpRequestItemKey>({
      query: ({ serviceId, id }) => ({
        method: "GET",
        url: `${url(serviceId)}/${id}`,
      }),
      providesTags: (_item, _error, { id }) => [idTag(type, id)],
    }),
    create: builder.mutation<Types["stored"], Types["create"]>({
      query: ({ serviceId, ...body }) => ({
        method: "POST",
        url: url(serviceId),
        body,
      }),
      invalidatesTags: (_item, error) =>
        invalidateTags(error, getItemChangeTags(type)),
    }),
    update: builder.mutation<Types["stored"], Types["update"]>({
      query: ({ serviceId, id, ...body }) => ({
        method: "PUT",
        url: `${url(serviceId)}/${id}`,
        body,
      }),
      invalidatesTags: (_item, error, { id }) =>
        invalidateTags(error, getItemChangeTags(type, id)),
    }),
    delete: builder.mutation<void, HttpRequestItemKey>({
      query: ({ serviceId, id }) => ({
        method: "DELETE",
        url: `${url(serviceId)}/${id}`,
      }),
      invalidatesTags: (_result, error, { id }) =>
        invalidateTags(error, getItemChangeTags(type, id)),
    }),
  };
}

export const httpRequestApi = EnterpriseApi.injectEndpoints({
  endpoints: (builder) => {
    const secret = getItemEndpoints(builder, "secret");
    const variable = getItemEndpoints(builder, "variable");
    return {
      listHttpServices: builder.query<HttpService[], void>({
        query: () => ({ method: "GET", url: "/api/ee/http-service" }),
        providesTags: (services = []) => [
          listTag("http-action-service"),
          ...services.map((service) =>
            idTag("http-action-service", service.id),
          ),
        ],
      }),
      getHttpService: builder.query<HttpService, HttpServiceId>({
        query: (id) => ({ method: "GET", url: serviceUrl(id) }),
        // a secret or variable write changes the status of a service, and invalidates the list
        providesTags: (service) => [
          listTag("http-action-service"),
          ...(service ? [idTag("http-action-service", service.id)] : []),
        ],
      }),
      listHttpRequestSecrets: secret.list,
      getHttpRequestSecret: secret.get,
      createHttpRequestSecret: secret.create,
      updateHttpRequestSecret: secret.update,
      deleteHttpRequestSecret: secret.delete,
      listHttpRequestVariables: variable.list,
      getHttpRequestVariable: variable.get,
      createHttpRequestVariable: variable.create,
      updateHttpRequestVariable: variable.update,
      deleteHttpRequestVariable: variable.delete,
    };
  },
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
