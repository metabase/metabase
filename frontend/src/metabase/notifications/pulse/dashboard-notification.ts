import { match } from "ts-pattern";

import {
  cronToBuilderValue,
  formatCron,
} from "metabase/common/components/Schedule/cron";
import {
  changeScheduleType,
  getScheduleDefaults,
} from "metabase/common/components/Schedule/domain";
import { isNotNull } from "metabase/utils/types";
import type {
  Channel,
  ChannelRecipient,
  CreateDashboardNotificationRequest,
  DashboardId,
  DashboardNotification,
  DashboardNotificationHandler,
  DraftDashboardSubscription,
  NotificationCronSubscription,
  NotificationDashboardCard,
  NotificationDashboardHandlerEmail,
  NotificationHandlerDetails,
  NotificationRecipientRawValue,
  NotificationRecipientUser,
  ScheduleSettings,
  SubscriptionSupportingCard,
  UpdateDashboardNotificationRequest,
  User,
  UserInfo,
} from "metabase-types/api";
import { isUserRecipient } from "metabase-types/guards";

/** A saved dashboard notification in the pulse shape the subscription sidebar edits. */
export type SavedDashboardSubscription = DraftDashboardSubscription &
  Required<
    Pick<
      DraftDashboardSubscription,
      "id" | "name" | "dashboard_id" | "parameters" | "skip_if_empty"
    >
  >;

type ChannelSchedule = Pick<
  Channel,
  "schedule_type" | "schedule_hour" | "schedule_day" | "schedule_frame"
>;

type DashboardNotificationRecipient =
  | NotificationRecipientUser
  | NotificationRecipientRawValue;

const HOURLY_SCHEDULE: ChannelSchedule = {
  schedule_type: "hourly",
  schedule_hour: null,
  schedule_day: null,
  schedule_frame: null,
};

/**
 * The cron of a channel's schedule, after clearing the fields its schedule type
 * doesn't use, so that it is one of the hourly, daily, weekly and monthly kinds
 * the server takes for a dashboard notification.
 */
export function getChannelScheduleCron(
  channel: Pick<ScheduleSettings, keyof ChannelSchedule> | undefined,
): string {
  const scheduleType = channel?.schedule_type ?? "hourly";
  const schedule = changeScheduleType(
    {
      schedule_type: scheduleType,
      schedule_hour: channel?.schedule_hour ?? null,
      schedule_day: channel?.schedule_day ?? null,
      schedule_frame: channel?.schedule_frame ?? null,
      schedule_minute: 0,
    },
    scheduleType,
    getScheduleDefaults,
  );
  return formatCron(schedule);
}

function getCronSchedule(cron: string | undefined): ChannelSchedule {
  const value = cronToBuilderValue(cron);
  if (value == null || value.schedule_type === "every_n_minutes") {
    return HOURLY_SCHEDULE;
  }
  return {
    schedule_type: value.schedule_type,
    schedule_hour: value.schedule_hour ?? null,
    schedule_day: value.schedule_day ?? null,
    schedule_frame: value.schedule_frame ?? null,
  };
}

function getUserInfoRecipient(user: UserInfo): User {
  // /api/pulse returned user recipients in this shape: the recipient picker
  // and the subscription formatters read only their id, names and email
  return user as User;
}

function getChannelRecipient(
  recipient: DashboardNotificationRecipient,
  users: User[],
): ChannelRecipient | null {
  if (recipient.type === "notification-recipient/raw-value") {
    return { email: recipient.details.value };
  }
  const user = users.find(({ id }) => id === recipient.user_id);
  if (user != null) {
    return user;
  }
  return recipient.user != null ? getUserInfoRecipient(recipient.user) : null;
}

function getChannelDetails(
  details: NotificationHandlerDetails | null | undefined,
): Pick<
  NonNullable<Channel["details"]>,
  "subject" | "attachment_only" | "include_pdf"
> {
  return {
    subject: details?.subject ?? undefined,
    attachment_only: details?.attachment_only ?? false,
    include_pdf: details?.include_pdf ?? false,
  };
}

function getHandlerChannel(
  handler: DashboardNotificationHandler,
  schedule: ChannelSchedule,
  users: User[],
): Channel {
  const common = { id: handler.id, enabled: handler.active ?? true };
  return match(handler)
    .with({ channel_type: "channel/email" }, (handler) => ({
      ...common,
      ...schedule,
      channel_type: "email" as const,
      recipients: (handler.recipients ?? [])
        .map((recipient) => getChannelRecipient(recipient, users))
        .filter(isNotNull),
      details: getChannelDetails(handler.details),
    }))
    .with({ channel_type: "channel/slack" }, (handler) => {
      const [recipient] = handler.recipients ?? [];
      return {
        ...common,
        ...schedule,
        channel_type: "slack" as const,
        recipients: [],
        details: {
          ...getChannelDetails(handler.details),
          channel: recipient?.details.value,
          channel_id: recipient?.details.channel_id,
        },
      };
    })
    .exhaustive();
}

function getSubscriptionCard(
  dashcard: NotificationDashboardCard,
  dashboardCards: SubscriptionSupportingCard[],
): SubscriptionSupportingCard | null {
  const dashboardCard = dashboardCards.find(
    (card) =>
      card.id === dashcard.card_id &&
      card.dashboard_card_id === dashcard.dashboard_card_id,
  );
  if (dashboardCard == null) {
    return null;
  }
  return {
    ...dashboardCard,
    include_csv: dashcard.include_csv ?? false,
    include_xls: dashcard.include_xls ?? false,
    format_rows: dashcard.format_rows ?? undefined,
    pivot_results: dashcard.pivot_results ?? undefined,
  };
}

function isShownRecipient(recipient: DashboardNotificationRecipient): boolean {
  return (
    recipient.type === "notification-recipient/raw-value" ||
    recipient.user != null
  );
}

/**
 * The handlers the sidebar shows as channels: an email handler that shows no
 * recipient is left out, unless it is the only handler.
 */
function getShownHandlers(
  handlers: DashboardNotificationHandler[],
): DashboardNotificationHandler[] {
  const shownHandlers = handlers.filter(
    (handler) =>
      handler.channel_type !== "channel/email" ||
      handler.recipients.some(isShownRecipient),
  );
  return shownHandlers.length > 0 ? shownHandlers : handlers;
}

type GetDashboardSubscriptionOpts = {
  dashboardName: string;
  dashboardCards: SubscriptionSupportingCard[];
  users: User[];
};

/**
 * A dashboard notification as the sidebar edits it, with one channel per
 * handler, all on the notification's schedule. Recipients are taken from
 * `users`, or from the notification when they aren't listed there, and the
 * cards and their download permissions from `dashboardCards`.
 */
export function getDashboardSubscription(
  notification: DashboardNotification,
  { dashboardName, dashboardCards, users }: GetDashboardSubscriptionOpts,
): SavedDashboardSubscription {
  const schedule = getCronSchedule(
    notification.subscriptions[0]?.cron_schedule,
  );
  return {
    id: notification.id,
    name: dashboardName,
    dashboard_id: notification.payload.dashboard_id,
    archived: !notification.active,
    creator_id: notification.creator_id,
    parameters: notification.payload.parameters ?? [],
    skip_if_empty: notification.payload.skip_if_empty ?? false,
    channels: getShownHandlers(notification.handlers).map((handler) =>
      getHandlerChannel(handler, schedule, users),
    ),
    cards: (notification.payload.dashboard_subscription_dashcards ?? [])
      .map((dashcard) => getSubscriptionCard(dashcard, dashboardCards))
      .filter(isNotNull),
  };
}

function getHandlerDetails(channel: Channel): NotificationHandlerDetails {
  return {
    subject: channel.details?.subject || null,
    attachment_only: channel.details?.attachment_only ?? false,
    include_pdf: channel.details?.include_pdf ?? false,
  };
}

function isSameRecipient(
  a: DashboardNotificationRecipient,
  b: DashboardNotificationRecipient,
): boolean {
  return a.type === "notification-recipient/user"
    ? b.type === "notification-recipient/user" && a.user_id === b.user_id
    : b.type === "notification-recipient/raw-value" &&
        a.details.value === b.details.value &&
        a.details.channel_id === b.details.channel_id;
}

function withRecipientIds<T extends DashboardNotificationRecipient>(
  recipients: T[],
  savedHandler: DashboardNotificationHandler | undefined,
): T[] {
  const savedRecipients: DashboardNotificationRecipient[] =
    savedHandler?.recipients ?? [];
  return recipients.map((recipient) => {
    const id = savedRecipients.find((saved) =>
      isSameRecipient(saved, recipient),
    )?.id;
    return id != null ? { ...recipient, id } : recipient;
  });
}

/**
 * The saved user recipients whose user is deactivated: the server sends them
 * with `user: null`, the sidebar doesn't show them, and a save keeps them.
 */
function getDeactivatedUserRecipients(
  savedHandler: DashboardNotificationHandler | undefined,
): NotificationRecipientUser[] {
  const savedRecipients: DashboardNotificationRecipient[] =
    savedHandler?.recipients ?? [];
  return savedRecipients
    .filter(
      (recipient): recipient is NotificationRecipientUser =>
        recipient.type === "notification-recipient/user" &&
        recipient.user == null,
    )
    .map(({ id, type, user_id, details }) => ({ id, type, user_id, details }));
}

function getEmailRecipient(
  recipient: ChannelRecipient,
): DashboardNotificationRecipient {
  return isUserRecipient(recipient)
    ? {
        type: "notification-recipient/user",
        user_id: recipient.id,
        details: null,
      }
    : {
        type: "notification-recipient/raw-value",
        details: { value: recipient.email },
      };
}

function getSlackRecipients(channel: Channel): NotificationRecipientRawValue[] {
  const value = channel.details?.channel;
  if (!value) {
    return [];
  }
  const channelId = channel.details?.channel_id;
  return [
    {
      type: "notification-recipient/raw-value",
      details: channelId ? { value, channel_id: channelId } : { value },
    },
  ];
}

/** The handler of an email or Slack channel, or null for any other channel. */
function getChannelHandler(
  channel: Channel,
  savedHandlers: DashboardNotificationHandler[],
): DashboardNotificationHandler | null {
  const savedHandler = savedHandlers.find(
    (handler) => channel.id != null && handler.id === channel.id,
  );
  const common = {
    ...(savedHandler?.id != null ? { id: savedHandler.id } : {}),
    active: channel.enabled ?? true,
    details: getHandlerDetails(channel),
  };
  return match(channel.channel_type)
    .with("email", () => ({
      ...common,
      channel_type: "channel/email" as const,
      recipients: [
        ...withRecipientIds(
          (channel.recipients ?? []).map(getEmailRecipient),
          savedHandler,
        ),
        ...getDeactivatedUserRecipients(savedHandler),
      ],
    }))
    .with("slack", () => ({
      ...common,
      channel_type: "channel/slack" as const,
      recipients: withRecipientIds(getSlackRecipients(channel), savedHandler),
    }))
    .with("http", () => null)
    .exhaustive();
}

/**
 * The saved email handlers that no channel holds, because the sidebar hid or
 * dropped them, sent back by id with their deactivated-user recipients, so
 * the server keeps them and restores their hidden recipients. A handler left
 * with no recipient stays, empty, and sends nothing.
 *
 * GDGT-3673: a saved email handler is never dropped from the PUT, because its
 * hidden recipients exist only on the server. Whatever replaces this adapter
 * must keep that rule.
 */
function getDroppedEmailHandlers(
  channels: Channel[],
  savedHandlers: DashboardNotificationHandler[],
): NotificationDashboardHandlerEmail[] {
  return getUnclaimedEmailHandlers(channels, savedHandlers).map((handler) => ({
    id: handler.id,
    channel_type: "channel/email",
    active: handler.active,
    details: handler.details,
    recipients: getDeactivatedUserRecipients(handler),
  }));
}

function getUnclaimedEmailHandlers(
  channels: Channel[],
  savedHandlers: DashboardNotificationHandler[],
): NotificationDashboardHandlerEmail[] {
  return savedHandlers.filter(
    (handler): handler is NotificationDashboardHandlerEmail =>
      handler.channel_type === "channel/email" &&
      handler.id != null &&
      !channels.some((channel) => channel.id === handler.id),
  );
}

/**
 * The channels, with each new email channel given the id of a saved email
 * handler that no channel holds, so that adding email again doesn't create a
 * second email handler.
 */
function withSavedEmailHandlerIds(
  channels: Channel[],
  savedHandlers: DashboardNotificationHandler[],
): Channel[] {
  const unclaimedIds = getUnclaimedEmailHandlers(channels, savedHandlers).map(
    (handler) => handler.id,
  );
  const newEmailChannels = channels.filter(
    (channel) => channel.channel_type === "email" && channel.id == null,
  );
  return channels.map((channel) => {
    const id = unclaimedIds[newEmailChannels.indexOf(channel)];
    return id != null ? { ...channel, id } : channel;
  });
}

function getDashcards(
  cards: SubscriptionSupportingCard[],
): NotificationDashboardCard[] {
  return cards.flatMap((card) =>
    card.id != null
      ? [
          {
            card_id: card.id,
            dashboard_card_id: card.dashboard_card_id,
            include_csv: card.include_csv,
            include_xls: card.include_xls,
            format_rows: card.format_rows,
            pivot_results: card.pivot_results,
          },
        ]
      : [],
  );
}

function getCronSubscription(
  subscription: DraftDashboardSubscription,
  savedSubscription?: NotificationCronSubscription,
): NotificationCronSubscription {
  return {
    ...(savedSubscription?.id != null ? { id: savedSubscription.id } : {}),
    type: "notification-subscription/cron",
    event_name: null,
    cron_schedule: getChannelScheduleCron(subscription.channels[0]),
    ui_display_type: "cron/builder",
  };
}

/**
 * The request that creates the subscription, or sends it unsaved, as a
 * notification of the dashboard `dashboardId`, without the ids of any saved rows.
 */
export function getCreateDashboardNotificationRequest(
  subscription: DraftDashboardSubscription,
  dashboardId: DashboardId,
): CreateDashboardNotificationRequest {
  return {
    payload_type: "notification/dashboard",
    payload: {
      dashboard_id: dashboardId,
      parameters: subscription.parameters ?? [],
      skip_if_empty: subscription.skip_if_empty ?? false,
      dashboard_subscription_dashcards: getDashcards(subscription.cards),
    },
    handlers: subscription.channels
      .map((channel) => getChannelHandler(channel, []))
      .filter(isNotNull),
    subscriptions: [getCronSubscription(subscription)],
  };
}

/**
 * The request that saves the edited subscription over the saved `notification`,
 * keeping its dashboard and the ids of its subscription, its handlers and their
 * recipients, so that the server updates these rows in place.
 */
export function getUpdateDashboardNotificationRequest(
  subscription: DraftDashboardSubscription,
  notification: DashboardNotification,
): UpdateDashboardNotificationRequest {
  const channels = withSavedEmailHandlerIds(
    subscription.channels,
    notification.handlers,
  );
  return {
    id: notification.id,
    active: notification.active,
    payload_type: "notification/dashboard",
    payload: {
      dashboard_id: notification.payload.dashboard_id,
      parameters: subscription.parameters ?? [],
      skip_if_empty: subscription.skip_if_empty ?? false,
      dashboard_subscription_dashcards: getDashcards(subscription.cards),
    },
    handlers: [
      ...channels
        .map((channel) => getChannelHandler(channel, notification.handlers))
        .filter(isNotNull),
      ...getDroppedEmailHandlers(channels, notification.handlers),
    ],
    subscriptions: [
      getCronSubscription(subscription, notification.subscriptions[0]),
    ],
  };
}

/** The saved `notification` whole, as a request that updates it, such as an archive or a restore. */
export function getDashboardNotificationUpdate(
  notification: DashboardNotification,
): UpdateDashboardNotificationRequest {
  const [subscription, ...otherSubscriptions] = notification.subscriptions;
  if (subscription == null || otherSubscriptions.length > 0) {
    throw new Error("A dashboard notification has exactly one subscription");
  }
  return { ...notification, subscriptions: [subscription] };
}
