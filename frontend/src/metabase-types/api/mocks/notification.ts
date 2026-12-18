import type {
  AdminCardNotification,
  AdminDashboardNotification,
  CardNotification,
  DashboardNotification,
  NotificationCronSubscription,
  NotificationDashboardCard,
  NotificationDashboardHandlerEmail,
  NotificationDashboardPayload,
  NotificationHandlerDetails,
  NotificationHandlerEmail,
  NotificationHandlerHttp,
  NotificationHandlerSlack,
  NotificationRecipientUser,
} from "metabase-types/api";
import { createMockUserInfo } from "metabase-types/api/mocks/user";

export const createMockNotification = (
  opts?: Partial<CardNotification>,
): CardNotification => ({
  payload_id: 7,
  payload: {
    id: 7,
    card_id: 1,
    send_once: false,
    send_condition: "has_result",
    created_at: "2025-01-07T18:40:47.245205+03:00",
    updated_at: "2025-01-07T18:40:47.245205+03:00",
  },
  creator: createMockUserInfo({ ...opts?.creator }),
  payload_type: "notification/card",
  handlers: [createMockNotificationHandlerEmail()],
  creator_id: 3,
  subscriptions: [createMockNotificationCronSubscription()],
  updated_at: "2025-01-07T18:40:47.245205+03:00",
  active: true,
  can_write: true,
  id: 10,
  created_at: "2025-01-07T18:40:47.245205+03:00",
  ...opts,
});

export const createMockNotificationDashboardCard = (
  opts?: Partial<NotificationDashboardCard>,
): NotificationDashboardCard => ({
  card_id: 1,
  dashboard_card_id: 1,
  include_csv: false,
  include_xls: false,
  format_rows: true,
  pivot_results: false,
  ...opts,
});

export const createMockNotificationDashboardPayload = (
  opts?: Partial<NotificationDashboardPayload>,
): NotificationDashboardPayload => ({
  id: 8,
  dashboard_id: 1,
  parameters: [],
  skip_if_empty: false,
  disable_links: false,
  dashboard_subscription_dashcards: [createMockNotificationDashboardCard()],
  ...opts,
});

export const createMockNotificationHandlerDetails = (
  opts?: Partial<NotificationHandlerDetails>,
): NotificationHandlerDetails => ({
  subject: null,
  attachment_only: false,
  include_pdf: false,
  ...opts,
});

export const createMockNotificationDashboardHandlerEmail = (
  opts?: Partial<NotificationDashboardHandlerEmail>,
): NotificationDashboardHandlerEmail => ({
  ...createMockNotificationHandlerEmail(),
  details: createMockNotificationHandlerDetails(),
  recipients: [createMockNotificationRecipientUser()],
  ...opts,
});

export const createMockDashboardNotification = (
  opts?: Partial<DashboardNotification>,
): DashboardNotification => ({
  payload_id: 8,
  payload: createMockNotificationDashboardPayload(),
  creator: createMockUserInfo({ ...opts?.creator }),
  payload_type: "notification/dashboard",
  handlers: [createMockNotificationDashboardHandlerEmail()],
  creator_id: 3,
  subscriptions: [createMockNotificationCronSubscription()],
  updated_at: "2025-01-07T18:40:47.245205+03:00",
  active: true,
  can_write: true,
  id: 11,
  created_at: "2025-01-07T18:40:47.245205+03:00",
  ...opts,
});

export const createMockNotificationHandlerEmail = (
  opts?: Partial<NotificationHandlerEmail>,
): NotificationHandlerEmail => ({
  template_id: null,
  channel_type: "channel/email",
  channel: null,
  template: null,
  recipients: [
    {
      type: "notification-recipient/user",
      updated_at: "2025-01-07T18:40:47.245205+03:00",
      permissions_group_id: null,
      details: null,
      id: 9,
      user_id: 1,
      notification_handler_id: 12,
      user: createMockUserInfo(),
      created_at: "2025-01-07T18:40:47.245205+03:00",
    },
  ],
  channel_id: null,
  updated_at: "2025-01-07T18:40:47.245205+03:00",
  notification_id: 10,
  active: true,
  id: 12,
  created_at: "2025-01-07T18:40:47.245205+03:00",
  ...opts,
});

export const createMockNotificationRecipientUser = (
  opts?: Partial<NotificationRecipientUser>,
): NotificationRecipientUser => ({
  type: "notification-recipient/user",
  updated_at: "2025-01-07T18:40:47.245205+03:00",
  permissions_group_id: null,
  details: null,
  id: 9,
  user_id: 1,
  notification_handler_id: 12,
  user: createMockUserInfo(),
  created_at: "2025-01-07T18:40:47.245205+03:00",
  ...opts,
});

export const createMockNotificationHandlerSlack = (
  opts?: Partial<NotificationHandlerSlack>,
): NotificationHandlerSlack => ({
  template_id: null,
  channel_type: "channel/slack",
  channel: null,
  template: null,
  recipients: [],
  channel_id: null,
  updated_at: "2025-01-07T18:40:47.245205+03:00",
  notification_id: 10,
  active: true,
  id: 13,
  created_at: "2025-01-07T18:40:47.245205+03:00",
  ...opts,
});

export const createMockNotificationHandlerHttp = (
  opts?: Partial<NotificationHandlerHttp>,
): NotificationHandlerHttp => ({
  template_id: null,
  channel_id: 1,
  channel_type: "channel/http",
  channel: null,
  template: null,
  recipients: [],
  updated_at: "2025-01-07T18:40:47.245205+03:00",
  notification_id: 10,
  active: true,
  id: 14,
  created_at: "2025-01-07T18:40:47.245205+03:00",
  ...opts,
});

export const createMockNotificationCronSubscription = (
  opts?: Partial<NotificationCronSubscription>,
): NotificationCronSubscription => ({
  id: 10,
  notification_id: 10,
  type: "notification-subscription/cron",
  event_name: null,
  created_at: "2025-01-07T18:40:47.245205+03:00",
  cron_schedule: "0 0 9 * * ?",
  ui_display_type: "cron/builder",
  ...opts,
});

export const createMockAdminNotification = (
  opts?: Partial<AdminCardNotification>,
): AdminCardNotification => ({
  ...createMockNotification(),
  creator_id: 1,
  creator: createMockUserInfo({ is_active: true }),
  last_check: null,
  last_send: null,
  ...opts,
});

export const createMockAdminDashboardNotification = (
  opts?: Partial<AdminDashboardNotification>,
): AdminDashboardNotification => ({
  ...createMockDashboardNotification(),
  creator_id: 1,
  creator: createMockUserInfo({ is_active: true }),
  last_check: null,
  last_send: null,
  card_name: null,
  dashboard_name: null,
  ...opts,
});
