import type {
  ChannelDetails,
  NotificationChannel,
  NotificationChannelUsageInfo,
} from "metabase-types/api";

import { Api } from "./api";
import { idTag, invalidateTags, listTag, provideChannelListTags } from "./tags";

const channelApi = Api.injectEndpoints({
  endpoints: (builder) => ({
    listChannels: builder.query<NotificationChannel[], void>({
      query: () => ({
        method: "GET",
        url: "/api/channel",
      }),
      providesTags: (channels = []) => provideChannelListTags(channels),
    }),
    getChannelUsageInfo: builder.query<
      NotificationChannelUsageInfo,
      NotificationChannel["id"]
    >({
      query: (id) => ({
        method: "GET",
        url: `/api/channel/${id}/usage-info`,
      }),
      providesTags: (_usageInfo, _error, id) => [
        idTag("channel", id),
        listTag("notification"),
      ],
    }),
    testChannel: builder.mutation<
      Record<string, any>,
      { details: Omit<ChannelDetails, "fe-form-type"> }
    >({
      query: (body) => ({
        method: "POST",
        url: "/api/channel/test",
        body: {
          ...body,
          type: "channel/http",
        },
      }),
    }),
    testSlackChannel: builder.mutation<Record<string, never>, string>({
      query: (channel) => ({
        method: "POST",
        url: "/api/channel/test",
        body: {
          type: "channel/slack",
          details: { channel },
        },
      }),
    }),
    createChannel: builder.mutation<
      NotificationChannel[],
      Omit<NotificationChannel, "created_at" | "updated_at" | "active" | "id">
    >({
      query: (body) => ({
        method: "POST",
        url: "/api/channel",
        body,
      }),
      invalidatesTags: (_, error) =>
        invalidateTags(error, [listTag("channel")]),
    }),
    editChannel: builder.mutation<
      NotificationChannel[],
      Omit<NotificationChannel, "created_at" | "updated_at" | "active" | "type">
    >({
      query: ({ id, ...body }) => ({
        method: "PUT",
        url: `/api/channel/${id}`,
        body,
      }),
      invalidatesTags: (_, error, { id }) =>
        invalidateTags(error, [listTag("channel"), idTag("channel", id)]),
    }),
    deleteChannel: builder.mutation<void, number>({
      query: (id) => ({
        method: "PUT",
        url: `/api/channel/${id}`,
        body: {
          active: false,
        },
      }),
      // deleting a channel removes it from alerts and stops those left without a destination
      invalidatesTags: (_, error, id) =>
        invalidateTags(error, [
          listTag("channel"),
          idTag("channel", id),
          "notification",
        ]),
    }),
  }),
});

export const {
  useListChannelsQuery,
  useLazyGetChannelUsageInfoQuery,
  useEditChannelMutation,
  useCreateChannelMutation,
  useDeleteChannelMutation,
  useTestChannelMutation,
  useTestSlackChannelMutation,
  endpoints: { listChannels },
} = channelApi;
