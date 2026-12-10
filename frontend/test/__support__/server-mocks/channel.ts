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
  { error }: { error?: string } = {},
) => {
  fetchMock.get(
    `path:/api/channel/${channelId}/usage-info`,
    error === undefined ? usageInfo : { status: 400, body: error },
  );
};

export const setupUpdateChannelEndpoint = (
  channel: NotificationChannel,
  { error }: { error?: string } = {},
) => {
  fetchMock.put(
    `path:/api/channel/${channel.id}`,
    error === undefined ? channel : { status: 400, body: error },
  );
};
