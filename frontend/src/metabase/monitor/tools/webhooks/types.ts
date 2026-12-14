import type {
  NotificationRunStatus,
  NotificationRunSummary,
  SortDirection,
  UserInfo,
} from "metabase-types/api";

import type { MOCK_MODES, SORT_COLUMN_VALUES } from "./constants";

export type WebhookId = number;

export type WebhookCreator = Pick<
  UserInfo,
  "id" | "common_name" | "email" | "is_active"
>;

export type Webhook = {
  id: WebhookId;
  name: string;
  url: string;
  active: boolean;
  creator: WebhookCreator;
  created_at: string;
  /** `null` until the webhook fires for the first time */
  last_delivery: NotificationRunSummary | null;
};

export type WebhookDelivery = NotificationRunSummary & {
  id: number;
};

export type WebhookSortColumn = (typeof SORT_COLUMN_VALUES)[number];

export type WebhookListParams = {
  limit: number;
  offset: number;
  query?: string;
  active?: boolean;
  last_delivery_status?: NotificationRunStatus;
  sort_column: WebhookSortColumn;
  sort_direction: SortDirection;
};

export type WebhookListResponse = {
  data: Webhook[];
  total: number;
};

export type MockMode = (typeof MOCK_MODES)[number];

export type WebhooksUrlState = {
  page: number;
  query: string;
  active: boolean | null;
  last_delivery_status: NotificationRunStatus | null;
  sort_column: WebhookSortColumn;
  sort_direction: SortDirection;
  mock: MockMode | null;
};

export type WebhooksFilterDraft = Pick<
  WebhooksUrlState,
  "active" | "last_delivery_status"
>;

export type RouteParams = {
  webhookId?: string;
};
