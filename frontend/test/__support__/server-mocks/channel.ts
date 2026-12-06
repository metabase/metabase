import fetchMock from "fetch-mock";

import type {
  NotificationChannel,
  NotificationChannelUsageInfo,
} from "metabase-types/api";

export const setupWebhookChannelsEndpoint = (
  channels: NotificationChannel[] = [],
) => {
  fetchMock.get("path:/api/channel", channels);
};

export const setupChannelUsageInfoEndpoint = (
  channelId: NotificationChannel["id"],
  usageInfo: NotificationChannelUsageInfo,
) => {
  fetchMock.get(`path:/api/channel/${channelId}/usage-info`, usageInfo);
};

export const setupUpdateChannelEndpoint = (channel: NotificationChannel) => {
  fetchMock.put(`path:/api/channel/${channel.id}`, channel);
};
