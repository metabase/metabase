import type { ChannelApiResponse } from "metabase-types/api";

import { Api } from "./api";
import { provideSubscriptionChannelListTags } from "./tags";

export const subscriptionApi = Api.injectEndpoints({
  endpoints: (builder) => ({
    getChannelInfo: builder.query<ChannelApiResponse, void>({
      query: () => ({
        method: "GET",
        url: `/api/channel/form-input`,
      }),
      providesTags: () => provideSubscriptionChannelListTags(),
    }),
  }),
});

export const { useGetChannelInfoQuery } = subscriptionApi;
