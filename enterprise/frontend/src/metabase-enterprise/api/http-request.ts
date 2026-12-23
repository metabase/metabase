import type {
  HttpRequestSecret,
  HttpRequestVariable,
  HttpService,
  HttpServiceId,
} from "metabase-types/api";

import { EnterpriseApi } from "./api";
import { idTag, listTag, provideHttpRequestItemListTags } from "./tags";

const httpRequestApi = EnterpriseApi.injectEndpoints({
  endpoints: (builder) => ({
    listHttpServices: builder.query<HttpService[], void>({
      query: () => ({ method: "GET", url: "/api/ee/http-service" }),
      providesTags: (services = []) => [
        listTag("http-action-service"),
        ...services.map((service) => idTag("http-action-service", service.id)),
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
  }),
});

export const {
  useListHttpServicesQuery,
  useListHttpRequestSecretsQuery,
  useListHttpRequestVariablesQuery,
} = httpRequestApi;
