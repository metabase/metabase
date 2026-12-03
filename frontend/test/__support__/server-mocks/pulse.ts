import fetchMock from "fetch-mock";

import type { DeepPartial } from "metabase/embedding-sdk/types/utils";
import type {
  ChannelApiResponse,
  DashboardSubscription,
  ListSubscriptionsRequest,
  UnsubscribeResponse,
} from "metabase-types/api";

export const setupNotificationChannelsEndpoints = (
  channelData: DeepPartial<Required<ChannelApiResponse["channels"]>>,
) => {
  fetchMock.get("path:/api/pulse/form_input", { channels: channelData });
};

export const setupUnsubscribeFromPulseEndpoint = (
  response: UnsubscribeResponse,
  { status = 200 }: { status?: number } = {},
) => {
  fetchMock.post("path:/api/pulse/unsubscribe", { status, body: response });
};

export const setupUndoUnsubscribeFromPulseEndpoint = (
  response: UnsubscribeResponse,
) => {
  fetchMock.post("path:/api/pulse/unsubscribe/undo", response);
};

export const setupSubscriptionEndpoint = (
  subscription: DashboardSubscription,
) => {
  fetchMock.get(`path:/api/pulse/${subscription.id}`, subscription);
};

export const setupUpdateSubscriptionEndpoint = (
  subscription: DashboardSubscription,
  response: object | number = subscription,
) => {
  fetchMock.put(`path:/api/pulse/${subscription.id}`, response);
};

export const setupUnsubscribeFromSubscriptionEndpoint = (
  subscription: DashboardSubscription,
  response: object | number = 204,
) => {
  fetchMock.delete(`path:/api/pulse/${subscription.id}/subscription`, response);
};

export const setupSubscriptionsEndpoint = (
  subscriptions: DashboardSubscription[],
  {
    delay,
    query,
  }: { delay?: number; query?: Partial<ListSubscriptionsRequest> } = {},
) => {
  fetchMock.get("path:/api/pulse", subscriptions, {
    delay,
    ...(query && { query: toQueryStrings(query) }),
  });
};

const toQueryStrings = (query: Partial<ListSubscriptionsRequest>) =>
  Object.fromEntries(
    Object.entries(query).map(([key, value]) => [key, String(value)]),
  );
