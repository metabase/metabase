import type { SortDirection } from "metabase-types/api/sorting";

import type { Card, CardId } from "./card";
import type { CollectionId } from "./collection";
import type { DashCardId, DashboardId } from "./dashboard";
import type { Channel, SlackChannelId } from "./notification-channels";
import type { PaginationRequest } from "./pagination";
import type { Parameter } from "./parameters";
import type { ScheduleDisplayType } from "./settings";
import type { UserId, UserInfo } from "./user";

export type NotificationId = number;

export type NotificationCardSendCondition =
  | "goal_above"
  | "goal_below"
  | "has_result";

type NotificationCardPayload = {
  card_id: CardId;
  card?: Card; // hydrated on the BE
  send_once: boolean;
  send_condition: NotificationCardSendCondition;

  id?: number;
  created_at?: string;
  updated_at?: string;
};

type NotificationCardData = {
  payload_type: "notification/card";
  // payload can be null when it's deleted from the database
  payload: NotificationCardPayload | null;
  payload_id?: number;
};

export type NotificationDashboardCard = {
  card_id: CardId;
  dashboard_card_id?: DashCardId | null;
  include_csv?: boolean | null;
  include_xls?: boolean | null;
  format_rows?: boolean | null;
  pivot_results?: boolean | null;
};

// hydrated by GET /api/notification, GET /api/notification/:id and the admin endpoints
export type NotificationPayloadDashboard = {
  id: DashboardId;
  name: string;
  archived: boolean;
  // the admin endpoints only
  collection_id?: CollectionId | null;
};

export type NotificationDashboardPayload = {
  // the server rejects a change of dashboard_id on update
  readonly dashboard_id: DashboardId;
  dashboard?: NotificationPayloadDashboard;
  parameters?: Parameter[] | null;
  skip_if_empty?: boolean | null;
  disable_links?: boolean | null;
  // ordered: a card's position is its index
  dashboard_subscription_dashcards?: NotificationDashboardCard[];

  id?: number;
};

type NotificationDashboardData = {
  payload_type: "notification/dashboard";
  payload: NotificationDashboardPayload;
  payload_id?: number;
};

export type NotificationRecipientUser = {
  type: "notification-recipient/user";
  user_id: number;
  permissions_group_id?: number | null;

  details: null;

  id?: number;
  notification_handler_id?: number;
  user?: UserInfo | null;
  created_at?: string;
  updated_at?: string;
};

export type NotificationRecipientRawValue = {
  type: "notification-recipient/raw-value";
  details: {
    value: string;
    channel_id?: SlackChannelId;
  };

  id?: number;
  created_at?: string;
  updated_at?: string;
};

export type NotificationRecipientGroup = {
  type: "notification-recipient/group";
  permissions_group_id: number;

  id?: number;
  created_at?: string;
  updated_at?: string;
};

export type NotificationRecipient =
  | NotificationRecipientUser
  | NotificationRecipientRawValue
  | NotificationRecipientGroup;

// an update replaces the details whole, so all keys travel together
export type NotificationHandlerDetails = {
  subject: string | null;
  attachment_only: boolean;
  include_pdf: boolean;
};

type NotificationHandlerBase = {
  notification_id?: NotificationId;
  template_id?: number | null;
  channel_id?: number | null;
  channel?: Channel | null;
  template?: unknown | null; // TODO: hydrated template
  active?: boolean;
  details?: NotificationHandlerDetails | null;

  id?: number;
  created_at?: string;
  updated_at?: string;
};

export type NotificationChannelType =
  | "channel/email"
  | "channel/slack"
  | "channel/http";

export type NotificationHandlerEmail = {
  channel_type: "channel/email";
  recipients?: NotificationRecipient[];
} & NotificationHandlerBase;

export type NotificationHandlerSlack = {
  channel_type: "channel/slack";
  recipients?: NotificationRecipientRawValue[];
} & NotificationHandlerBase;

export type NotificationHandlerHttp = {
  channel_id: number;
  channel_type: "channel/http";
  recipients?: NotificationRecipient[];
} & NotificationHandlerBase;

export type NotificationHandler =
  | NotificationHandlerEmail
  | NotificationHandlerSlack
  | NotificationHandlerHttp;

export type NotificationDashboardHandlerEmail = {
  channel_type: "channel/email";
  recipients?: (NotificationRecipientUser | NotificationRecipientRawValue)[];
} & NotificationHandlerBase;

// dashboard notifications take no group recipients and no http handlers
export type DashboardNotificationHandler =
  | NotificationDashboardHandlerEmail
  | NotificationHandlerSlack;

export type NotificationCronSubscription = {
  type: "notification-subscription/cron";
  event_name: null;
  cron_schedule: string;
  ui_display_type: ScheduleDisplayType;

  // only for existing notifications
  id?: number;
  notification_id?: number;
  created_at?: string;
  updated_at?: string;
};

export type ListNotificationsRequest = PaginationRequest & {
  include_inactive?: boolean;
  creator_id?: UserId;
  recipient_id?: UserId;
  creator_or_recipient_id?: UserId;
  card_id?: CardId;
  permission_group_id?: number;
  dashboard_id?: number;
  payload_type?: Notification["payload_type"];
};

export type ListDashboardNotificationsRequest = {
  dashboard_id: number;
  include_inactive?: boolean;
};

export type CreateAlertNotificationRequest = NotificationCardData & {
  handlers: NotificationHandler[];
  subscriptions: NotificationCronSubscription[];
};

// the server takes exactly one cron subscription on a dashboard notification
export type CreateDashboardNotificationRequest = NotificationDashboardData & {
  handlers: DashboardNotificationHandler[];
  subscriptions: [NotificationCronSubscription];
};

export type CreateNotificationRequest =
  | CreateAlertNotificationRequest
  | CreateDashboardNotificationRequest;

export type UpdateAlertNotificationRequest = NotificationCardData & {
  id: NotificationId;
  active: boolean;
  handlers: NotificationHandler[];
  subscriptions: NotificationCronSubscription[];
  creator_id?: UserId;
};

export type UpdateDashboardNotificationRequest = NotificationDashboardData & {
  id: NotificationId;
  active: boolean;
  handlers: DashboardNotificationHandler[];
  subscriptions: [NotificationCronSubscription];
  creator_id?: UserId;
};

export type UpdateNotificationRequest =
  | UpdateAlertNotificationRequest
  | UpdateDashboardNotificationRequest;

type NotificationCommon<THandler extends NotificationHandler> = {
  id: NotificationId;
  active: boolean;

  handlers: THandler[];
  subscriptions: NotificationCronSubscription[];

  creator_id: UserId;
  creator: UserInfo;

  // on /api/notification responses; the recipient flags count recipients hidden from the caller
  can_write?: boolean;
  caller_is_recipient?: boolean;
  has_other_recipients?: boolean;

  updated_at?: string;
  created_at?: string;
};

export type CardNotification = NotificationCardData &
  NotificationCommon<NotificationHandler>;

export type DashboardNotification = NotificationDashboardData &
  NotificationCommon<DashboardNotificationHandler>;

export type Notification = CardNotification | DashboardNotification;

export type NotificationRunStatus = "failing" | "successful";

export type NotificationRunSummary = {
  at: string;
  error: string | null;
  status: NotificationRunStatus;
};

export type NotificationChannelSendEntry = {
  channel_type: NotificationChannelType;
  status: NotificationRunStatus;
  error: string | null;
};

export type NotificationTickSendEntry = {
  at: string;
  status: NotificationRunStatus;
  error: string | null;
  channels: NotificationChannelSendEntry[];
};

export type SendNotificationStatus = "sent" | "skipped";

export type SendNotificationResponse = {
  status: SendNotificationStatus;
  skip_reason?: string | null;
};

export type AdminNotificationSortColumn =
  | "id"
  | "last_send"
  | "last_check"
  | "card_name"
  | "dashboard_name"
  | "creator_name"
  | "updated_at";

// Admin notifications carry a nullable creator: the row may have no creator, or
// a deactivated one (the "Ownerless" tab). The UI labels the creator as "Owner".
type AdminNotificationFields = {
  creator_id: UserId | null;
  creator: UserInfo | null;
  last_check: NotificationRunSummary | null;
  last_send: NotificationRunSummary | null;
  card_name?: string | null;
  dashboard_name?: string | null;
  creator_name?: string | null;
};

export type AdminCardNotification = Omit<
  CardNotification,
  "creator_id" | "creator"
> &
  AdminNotificationFields;

export type AdminDashboardNotification = Omit<
  DashboardNotification,
  "creator_id" | "creator"
> &
  AdminNotificationFields;

export type AdminNotification =
  | AdminCardNotification
  | AdminDashboardNotification;

export type AdminNotificationDetail = AdminNotification & {
  check_history: NotificationRunSummary[];
  send_history: NotificationTickSendEntry[];
};

export type AdminNotificationListParams = {
  limit?: number;
  offset?: number;
  active?: boolean;
  creator_id?: UserId;
  creator_active?: boolean;
  creatorless?: boolean;
  payload_type?: Notification["payload_type"];
  card_id?: CardId;
  dashboard_id?: DashboardId;
  recipient_email?: string;
  channel?: NotificationChannelType | NotificationChannelType[];
  last_send_status?: NotificationRunStatus;
  last_check_status?: NotificationRunStatus;
  query?: string;
  sort_column?: AdminNotificationSortColumn;
  sort_direction?: SortDirection;
};

export type AdminNotificationCountsResponse = {
  all: number;
  failing: number;
  ownerless: number;
};

export type AdminNotificationListResponse = {
  data: AdminNotification[];
  total: number;
  limit: number | null;
  offset: number | null;
};

export type BulkNotificationAction = "archive" | "change-creator";

export type BulkNotificationPayload = {
  notification_ids: NotificationId[];
  action: BulkNotificationAction;
  creator_id?: UserId;
};

// Unauthenticated, hash-based email unsubscribe. Exactly one id key is sent:
// pulse-id for links in emails sent by the legacy pulse system.
export type UnsubscribeRequest = {
  hash: string;
  email: string;
  "pulse-id"?: string;
  "notification-handler-id"?: string;
};

export type UnsubscribeResponse = {
  status?: string;
  title: string;
  undo_token: string;
};

export type UndoUnsubscribeRequest = { undo_token: string };

export type UndoUnsubscribeResponse = Omit<UnsubscribeResponse, "undo_token">;
