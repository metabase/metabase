import type { BaseQueryFn } from "@reduxjs/toolkit/query";
import type { TypedUseQueryHookResult } from "@reduxjs/toolkit/query/react";

import type {
  Card,
  CardDisplayType,
  CreateRecentRequest,
  Dashboard,
  PopularItem,
  PopularItemsResponse,
  RecentCollectionItem,
  RecentItem,
  RecentModel,
  RecentTableItem,
  RecentsRequest,
  RecentsResponse,
} from "metabase-types/api";

import { Api } from "./api";
import {
  idTag,
  invalidateTags,
  listTag,
  provideActivityItemListTags,
} from "./tags";

export const activityApi = Api.injectEndpoints({
  endpoints: (builder) => ({
    listRecents: builder.query<RecentItem[], RecentsRequest | void>({
      query: ({ context, include_metadata } = {}) => {
        const contextParams = [];

        if (context) {
          // concat() because sorting mutates the array
          // and we don't want to mutate the original context array
          context
            .concat()
            .sort()
            .forEach((ctx) => {
              contextParams.push(`context=${ctx}`);
            });
        } else {
          contextParams.push("context=views");
        }

        if (include_metadata != null) {
          contextParams.push(`include_metadata=${include_metadata}`);
        }

        return {
          method: "GET",
          url: `/api/activity/recents?${contextParams.join("&")}`,
        };
      },
      transformResponse: (response: RecentsResponse) => response?.recents,
      providesTags: (items) => provideActivityItemListTags(items ?? []),
    }),
    listPopularItems: builder.query<PopularItem[], void>({
      query: () => ({
        method: "GET",
        url: "/api/activity/popular_items",
      }),
      transformResponse: (response: PopularItemsResponse) =>
        response?.popular_items,
      providesTags: (items) => provideActivityItemListTags(items ?? []),
    }),
    logRecentItem: builder.mutation<void, Omit<CreateRecentRequest, "context">>(
      {
        query: ({ model_id, model }) => ({
          method: "POST",
          url: "/api/activity/recents",
          body: {
            model_id,
            model,
            context: "selection",
          },
        }),
        invalidatesTags: (_, error) =>
          invalidateTags(error, [listTag("activity")]),
      },
    ),
    getMostRecentlyViewedDashboard: builder.query<Dashboard | null, void>({
      query: () => ({
        method: "GET",
        url: "/api/activity/most_recently_viewed_dashboard",
      }),
      providesTags: (dashboard) =>
        dashboard ? [idTag("dashboard", dashboard.id)] : [],
    }),
  }),
});

export const {
  useGetMostRecentlyViewedDashboardQuery,
  useListPopularItemsQuery,
  useLogRecentItemMutation,
} = activityApi;

// `selectFromResult` would change the shape of the result, which
// `useListRecentsQuery` always types as the full list of recents
type GetRecentsQueryOptions = Omit<
  NonNullable<Parameters<typeof activityApi.useListRecentsQuery>[1]>,
  "selectFromResult"
>;

// Makes it possible and type-safe to use the `include_metadata` parameter
// in the `useListRecentsQuery` hook. If `include_metadata` is set to `true`,
// the returned cards, metrics and models will include the `result_metadata`
// property. Other items never have it, and models have no `display`.
type RecentItemWithMetadata =
  | RecentTableItem
  | (RecentCollectionItem & { model: "collection" | "dashboard" | "document" })
  | (RecentQuestionWithMetadata & { model: "card" })
  | (RecentQuestionWithMetadata & { model: "metric" })
  | (RecentModel & { result_metadata: Card["result_metadata"] });

type RecentQuestionWithMetadata = RecentCollectionItem & {
  display: CardDisplayType;
  result_metadata: Card["result_metadata"];
};

export function useListRecentsQuery<T extends boolean | undefined = undefined>(
  params?:
    | ({ include_metadata?: T } & Omit<RecentsRequest, "include_metadata">)
    | void,
  options?: GetRecentsQueryOptions,
) {
  type ResultType = T extends true ? RecentItemWithMetadata : RecentItem;
  // The server returns the metadata fields only when `include_metadata` is true,
  // and an RTK endpoint cannot make its result type depend on its argument.
  return activityApi.endpoints.listRecents.useQuery(
    params,
    options,
  ) as TypedUseQueryHookResult<
    ResultType[],
    RecentsRequest | void,
    BaseQueryFn
  >;
}
