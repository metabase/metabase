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

export const setupChannelUsageInfoErrorEndpoint = (
  channelId: NotificationChannel["id"],
  { status = 400, message }: { status?: number; message: string },
) => {
  fetchMock.get(`path:/api/channel/${channelId}/usage-info`, {
    status,
    body: message,
  });
};

export const setupUpdateChannelErrorEndpoint = (
  channel: NotificationChannel,
  { status = 400, message }: { status?: number; message: string },
) => {
  fetchMock.put(`path:/api/channel/${channel.id}`, { status, body: message });
};
