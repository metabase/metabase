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
  usageInfo:
    | NotificationChannelUsageInfo
    | Promise<NotificationChannelUsageInfo>,
  { error }: { error?: string } = {},
) => {
  fetchMock.get(
    `path:/api/channel/${channelId}/usage-info`,
    error === undefined ? usageInfo : { status: 400, body: error },
  );
};

export const setupUpdateChannelEndpoint = (
  channel: NotificationChannel,
  {
    error,
    response = channel,
  }: {
    error?: string;
    response?: Promise<NotificationChannel> | NotificationChannel;
  } = {},
) => {
  fetchMock.put(
    `path:/api/channel/${channel.id}`,
    error === undefined ? response : { status: 400, body: error },
  );
};
