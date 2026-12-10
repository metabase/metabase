import type { SdkOutdatedReactHost } from "metabase-types/api";

import { Api } from "./api";

export const embeddingSdkApi = Api.injectEndpoints({
  endpoints: (builder) => ({
    listSdkOutdatedReactHosts: builder.query<SdkOutdatedReactHost[], void>({
      // The path still says React 18, the version the endpoint first tracked.
      query: () => `/api/embedding-sdk/react-18-hosts`,
    }),
  }),
});

export const { useListSdkOutdatedReactHostsQuery } = embeddingSdkApi;
