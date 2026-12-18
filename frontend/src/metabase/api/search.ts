import type { SearchRequest, SearchResponse } from "metabase-types/api";

import { registerSearchStarted, trackFulfilledSearch } from "./analytics";
import { Api } from "./api";
import { provideSearchItemListTags } from "./tags";
import { handleQueryFulfilled } from "./utils/lifecycle";

// A remote sync worktree whose search index is not built yet answers 503 until
// it is. The client's default retries would keep a search waiting for about
// 17 minutes; these ride out a brief outage, about 7 seconds.
const SEARCH_MAX_RETRIES = 3;

export const searchApi = Api.injectEndpoints({
  endpoints: (builder) => ({
    search: builder.query<SearchResponse, SearchRequest>({
      query: (params) => ({
        method: "GET",
        url: "/api/search",
        params,
      }),
      extraOptions: { maxRetries: SEARCH_MAX_RETRIES },
      providesTags: (response, error, { models }) =>
        provideSearchItemListTags(response?.data ?? [], models),
      onQueryStarted: (args, { queryFulfilled, requestId }) => {
        registerSearchStarted(args, requestId);
        const start = Date.now();
        return handleQueryFulfilled(queryFulfilled, (data) =>
          trackFulfilledSearch(args, data, Date.now() - start, requestId),
        );
      },
    }),
  }),
});

export const { useSearchQuery } = searchApi;
