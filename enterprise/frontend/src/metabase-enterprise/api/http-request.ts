import type { HttpService } from "metabase-types/api";

import { EnterpriseApi } from "./api";
import { idTag, listTag } from "./tags";

const httpRequestApi = EnterpriseApi.injectEndpoints({
  endpoints: (builder) => ({
    listHttpServices: builder.query<HttpService[], void>({
      query: () => ({ method: "GET", url: "/api/ee/http-service" }),
      providesTags: (services = []) => [
        listTag("http-action-service"),
        ...services.map((service) => idTag("http-action-service", service.id)),
      ],
    }),
  }),
});

export const { useListHttpServicesQuery } = httpRequestApi;
