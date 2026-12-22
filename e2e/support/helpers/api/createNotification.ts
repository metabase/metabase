import type {
  CardId,
  CreateAlertNotificationRequest,
  CreateDashboardNotificationRequest,
  DashboardId,
  DashboardNotification,
  DashboardNotificationHandler,
  Notification,
  NotificationCardSendCondition,
  NotificationDashboardCard,
  NotificationHandler,
  NotificationHandlerDetails,
  Parameter,
  UserId,
} from "metabase-types/api";

export const createQuestionAlert = ({
  card_id = 1,
  send_once = false,
  send_condition = "has_result",
  user_id,
  cron_schedule = "0 0 9 * * ?",
  handlers,
}: {
  card_id: CardId;
  send_once: boolean;
  send_condition: NotificationCardSendCondition;
  user_id: UserId;
  cron_schedule: string;
  handlers?: NotificationHandler[];
}): Cypress.Chainable<Cypress.Response<Notification>> => {
  cy.log("Create a question alert");

  const body: CreateAlertNotificationRequest = {
    payload_type: "notification/card",
    payload: { card_id, send_once, send_condition },
    handlers: handlers || [
      {
        channel_type: "channel/email",
        recipients: [
          { type: "notification-recipient/user", user_id, details: null },
        ],
      },
    ],
    subscriptions: [
      {
        type: "notification-subscription/cron",
        event_name: null,
        cron_schedule,
      },
    ],
  };

  return cy.request<Notification>("POST", "/api/notification", body);
};

const HOURLY_CRON_SCHEDULE = "0 0 * * * ? *";

const DEFAULT_HANDLER_DETAILS: NotificationHandlerDetails = {
  subject: null,
  attachment_only: false,
  include_pdf: false,
};

/**
 * Creates a dashboard subscription through POST /api/notification.
 * `cron_schedule` must be one of the legacy hourly, daily, weekly or monthly
 * schedules, e.g. "0 0 8 * * ? *" (daily at 8) or "0 0 8 ? * 2#1 *" (first
 * Monday of the month at 8). A handler without `details` gets the defaults.
 */
export const createDashboardSubscription = ({
  dashboard_id,
  handler,
  dashcards = [],
  parameters = [],
  skip_if_empty = false,
  cron_schedule = HOURLY_CRON_SCHEDULE,
}: {
  dashboard_id: DashboardId;
  handler: DashboardNotificationHandler;
  dashcards?: NotificationDashboardCard[];
  parameters?: Parameter[];
  skip_if_empty?: boolean;
  cron_schedule?: string;
}): Cypress.Chainable<Cypress.Response<DashboardNotification>> => {
  cy.log("Create a dashboard subscription");

  const body: CreateDashboardNotificationRequest = {
    payload_type: "notification/dashboard",
    payload: {
      dashboard_id,
      parameters,
      skip_if_empty,
      dashboard_subscription_dashcards: dashcards,
    },
    handlers: [
      { ...handler, details: handler.details ?? DEFAULT_HANDLER_DETAILS },
    ],
    subscriptions: [
      {
        type: "notification-subscription/cron",
        event_name: null,
        cron_schedule,
        ui_display_type: "cron/builder",
      },
    ],
  };

  return cy.request<DashboardNotification>("POST", "/api/notification", body);
};
