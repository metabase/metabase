import { match } from "ts-pattern";

import {
  cronToBuilderValue,
  formatCron,
} from "metabase/common/components/Schedule/cron";
import {
  changeScheduleType,
  getScheduleDefaults,
} from "metabase/common/components/Schedule/domain";
import { type RecipientPickerValue, recipientIsValid } from "metabase/pulse";
import { normalizeCronSpacing } from "metabase/utils/cron";
import { isNotNull } from "metabase/utils/types";
import { normalizeParameterValue } from "metabase-lib/v1/parameters/utils/parameter-values";
import type {
  ChannelApiResponse,
  ChannelSpec,
  CreateDashboardNotificationRequest,
  DashboardId,
  DashboardNotification,
  DashboardNotificationHandler,
  NotificationCronSubscription,
  NotificationDashboardCard,
  NotificationDashboardHandlerEmail,
  NotificationDashboardPayload,
  NotificationHandler,
  NotificationHandlerDetails,
  NotificationHandlerSlack,
  NotificationId,
  NotificationRecipientRawValue,
  NotificationRecipientUser,
  Parameter,
  ScheduleSettings,
  SubscriptionSupportingCard,
  UpdateDashboardNotificationRequest,
  User,
} from "metabase-types/api";
import { isUserRecipient } from "metabase-types/guards";

/** A dashboard notification as the subscription sidebar edits it. */
export type DashboardNotificationDraft = Omit<
  CreateDashboardNotificationRequest,
  "subscriptions"
> & {
  id?: NotificationId;
  active?: boolean;
  subscriptions: NotificationCronSubscription[];
};

/**
 * The subscription sidebar's draft. The schedule is kept beside the
 * notification because the form can hold a schedule that misses its hour,
 * which has no cron; it is written to the notification's cron on save.
 * `cron_schedule` is the saved cron, which a save keeps until the schedule is
 * edited.
 */
export type DashboardSubscriptionDraft = {
  notification: DashboardNotificationDraft;
  schedule: ScheduleSettings;
  cron_schedule?: string;
};

type ChannelSpecs = ChannelApiResponse["channels"];

type DashboardNotificationRecipient =
  | NotificationRecipientUser
  | NotificationRecipientRawValue;

const HOURLY_SCHEDULE: ScheduleSettings = {
  schedule_type: "hourly",
  schedule_hour: null,
  schedule_day: null,
  schedule_frame: null,
};

const DEFAULT_HANDLER_DETAILS: NotificationHandlerDetails = {
  subject: null,
  attachment_only: false,
  include_pdf: false,
};

/** The channel type of the form input that edits a handler. */
export function getHandlerChannelType(
  handler: DashboardNotificationHandler,
): "email" | "slack" {
  return handler.channel_type === "channel/email" ? "email" : "slack";
}

/**
 * The cron of a schedule, after clearing the fields its schedule type doesn't
 * use and filling the ones it misses, so that it is one of the hourly, daily,
 * weekly and monthly kinds the server takes for a dashboard notification.
 */
export function getScheduleCron(
  schedule: Partial<ScheduleSettings> | undefined,
): string {
  const scheduleType = schedule?.schedule_type ?? "hourly";
  return formatCron(
    changeScheduleType(
      {
        schedule_type: scheduleType,
        schedule_hour: schedule?.schedule_hour ?? null,
        schedule_day: schedule?.schedule_day ?? null,
        schedule_frame: schedule?.schedule_frame ?? null,
        schedule_minute: 0,
      },
      scheduleType,
      getScheduleDefaults,
    ),
  );
}

function parseCron(cron: string | undefined) {
  try {
    return cronToBuilderValue(cron && normalizeCronSpacing(cron));
  } catch {
    return null;
  }
}

/** The schedule of a cron, or null when the schedule form can't show it. */
export function parseCronSchedule(
  cron: string | undefined,
): ScheduleSettings | null {
  const value = parseCron(cron);
  if (value == null || value.schedule_type === "every_n_minutes") {
    return null;
  }
  return {
    schedule_type: value.schedule_type,
    schedule_hour: value.schedule_hour ?? null,
    schedule_day: value.schedule_day ?? null,
    schedule_frame: value.schedule_frame ?? null,
  };
}

/** The schedule of a cron, or hourly when the schedule form can't show it. */
export function getCronSchedule(cron: string | undefined): ScheduleSettings {
  return parseCronSchedule(cron) ?? HOURLY_SCHEDULE;
}

/** Whether a schedule has every field its type needs. */
export function isScheduleValid({
  schedule_type,
  schedule_hour,
  schedule_day,
  schedule_frame,
}: ScheduleSettings): boolean {
  return match(schedule_type)
    .with("hourly", () => true)
    .with("daily", () => schedule_hour != null)
    .with("weekly", () => schedule_day != null && schedule_hour != null)
    .with(
      "monthly",
      () =>
        schedule_hour != null &&
        (schedule_frame != null || schedule_day != null),
    )
    .otherwise(() => false);
}

/**
 * Whether the sidebar shows a recipient: a user recipient whose user is
 * deactivated comes with `user: null` and is not shown.
 */
export function isShownRecipient(
  recipient: DashboardNotificationRecipient,
): boolean {
  return (
    recipient.type === "notification-recipient/raw-value" ||
    recipient.user != null
  );
}

/**
 * The handlers the sidebar shows: an email handler that shows no recipient is
 * left out, unless it is the only handler.
 */
export function getShownHandlers<T extends DashboardNotificationHandler>(
  handlers: T[],
): T[] {
  const shownHandlers = handlers.filter(
    (handler) =>
      handler.channel_type !== "channel/email" ||
      (handler.recipients ?? []).some(isShownRecipient),
  );
  return shownHandlers.length > 0 ? shownHandlers : handlers;
}

/**
 * The handler that a subscription's card in the list shows and opens: the
 * first shown handler that is active, else the first shown handler.
 */
export function getListedHandler<T extends DashboardNotificationHandler>(
  handlers: T[],
): T | undefined {
  const shownHandlers = getShownHandlers(handlers);
  return (
    shownHandlers.find((handler) => handler.active !== false) ??
    shownHandlers[0]
  );
}

/**
 * The first handler the sidebar shows when it can edit it: an email or Slack
 * handler of a channel the form input lists, set up or not.
 */
export function getEditableHandler<T extends NotificationHandler>(
  handler: T | undefined,
  channelInfo: ChannelApiResponse,
): T | null {
  const isEditable =
    handler != null &&
    (handler.channel_type === "channel/email"
      ? channelInfo.channels.email != null
      : handler.channel_type === "channel/slack" &&
        channelInfo.channels.slack != null);
  return isEditable ? handler : null;
}

/**
 * The recipients of an email handler that the sidebar shows, as the recipient
 * picker takes them. A user comes from `users`, or from the recipient when
 * `users` doesn't list it.
 */
export function getShownRecipients(
  handler: NotificationDashboardHandlerEmail,
  users: User[],
): RecipientPickerValue[] {
  return (handler.recipients ?? [])
    .map((recipient): RecipientPickerValue | null => {
      if (recipient.type === "notification-recipient/raw-value") {
        return { email: recipient.details.value, entityId: recipient.id };
      }
      if (recipient.user == null) {
        return null;
      }
      const listedUser = users.find(({ id }) => id === recipient.user_id);
      // the picker and the subscription formatters read only the id, names
      // and email of a user, which the hydrated recipient has
      const user = listedUser ?? (recipient.user as User);
      return { ...user, entityId: recipient.id };
    })
    .filter(isNotNull);
}

function getPickedRecipient(
  value: RecipientPickerValue,
): DashboardNotificationRecipient {
  const id = value.entityId != null ? { id: value.entityId } : {};
  return isUserRecipient(value)
    ? {
        ...id,
        type: "notification-recipient/user",
        user_id: value.id,
        details: null,
        user: value,
      }
    : {
        ...id,
        type: "notification-recipient/raw-value",
        details: { value: value.email },
      };
}

/**
 * The email handler with the recipients picked in the sidebar, followed by
 * those the sidebar doesn't show, which a save keeps.
 */
export function withPickedRecipients(
  handler: NotificationDashboardHandlerEmail,
  values: RecipientPickerValue[],
): NotificationDashboardHandlerEmail {
  return {
    ...handler,
    recipients: [
      ...values.map(getPickedRecipient),
      ...(handler.recipients ?? []).filter(
        (recipient) => !isShownRecipient(recipient),
      ),
    ],
  };
}

function isSameRawRecipient(
  a: NotificationRecipientRawValue,
  b: NotificationRecipientRawValue,
): boolean {
  return (
    a.details.value === b.details.value &&
    a.details.channel_id === b.details.channel_id
  );
}

/**
 * The edited Slack handler, with each recipient given the id of the saved
 * recipient of the same channel, so that a save updates that recipient
 * rather than replacing it.
 */
export function withSavedSlackRecipientIds(
  handler: NotificationHandlerSlack,
  savedHandler: DashboardNotificationHandler | undefined,
): NotificationHandlerSlack {
  if (savedHandler?.channel_type !== "channel/slack") {
    return handler;
  }
  return {
    ...handler,
    recipients: (handler.recipients ?? []).map((recipient) => {
      const id = savedHandler.recipients?.find((saved) =>
        isSameRawRecipient(saved, recipient),
      )?.id;
      return id != null ? { ...recipient, id } : recipient;
    }),
  };
}

/** A handler's details with every key set, as an update replaces them whole. */
export function getHandlerDetails(
  details: Partial<NotificationHandlerDetails> | null | undefined,
): NotificationHandlerDetails {
  return {
    subject: details?.subject || null,
    attachment_only: details?.attachment_only ?? false,
    include_pdf: details?.include_pdf ?? false,
  };
}

function isValidEmailRecipient(
  recipient: DashboardNotificationRecipient,
): boolean {
  return (
    recipient.type === "notification-recipient/user" ||
    recipientIsValid({ email: recipient.details.value })
  );
}

/** Whether the sidebar can send to a handler: a Slack channel, or at least one valid email recipient shown. */
export function isHandlerTargetValid(
  handler: DashboardNotificationHandler,
  channelSpecs: ChannelSpecs,
): boolean {
  if (channelSpecs[getHandlerChannelType(handler)] == null) {
    return false;
  }
  if (handler.channel_type === "channel/slack") {
    return Boolean(handler.recipients?.[0]?.details.value);
  }
  const shownRecipients = (handler.recipients ?? []).filter(isShownRecipient);
  return (
    shownRecipients.length > 0 && shownRecipients.every(isValidEmailRecipient)
  );
}

/** Whether the draft can be saved: its schedule is set and it can send to at least one handler. */
export function isSubscriptionDraftValid(
  { notification, schedule }: DashboardSubscriptionDraft,
  channelSpecs: ChannelSpecs,
): boolean {
  return (
    isScheduleValid(schedule) &&
    notification.handlers.some((handler) =>
      isHandlerTargetValid(handler, channelSpecs),
    )
  );
}

function getNewHandler(
  channelType: ChannelSpec["type"],
): DashboardNotificationHandler {
  const common = { active: true, details: DEFAULT_HANDLER_DETAILS };
  return channelType === "slack"
    ? { ...common, channel_type: "channel/slack", recipients: [] }
    : { ...common, channel_type: "channel/email", recipients: [] };
}

/** A new subscription of the dashboard `dashboardId`, with one handler of the channel `channelSpec`. */
export function getNewSubscriptionDraft(
  dashboardId: DashboardId,
  channelSpec: ChannelSpec,
): DashboardSubscriptionDraft {
  return {
    notification: {
      payload_type: "notification/dashboard",
      payload: {
        dashboard_id: dashboardId,
        parameters: [],
        skip_if_empty: false,
        dashboard_subscription_dashcards: [],
      },
      handlers: [getNewHandler(channelSpec.type)],
      subscriptions: [],
    },
    schedule: {
      schedule_type: channelSpec.schedules[0],
      schedule_day: "mon",
      schedule_frame: "first",
    },
  };
}

/** The saved `notification` as a draft, on the schedule of its cron. */
export function getSubscriptionDraft(
  notification: DashboardNotification,
): DashboardSubscriptionDraft {
  const cronSchedule = notification.subscriptions[0]?.cron_schedule;
  return {
    notification,
    schedule: getCronSchedule(cronSchedule),
    cron_schedule: cronSchedule,
  };
}

/**
 * The cards of the dashboard that a subscription can attach, each with the
 * attachment options the notification has for it. Options without a
 * dashboard card, as a migration can leave them, go to the card's only
 * dashboard card.
 */
export function getSubscriptionCards(
  dashboardCards: SubscriptionSupportingCard[],
  dashcards: NotificationDashboardCard[] | undefined,
): SubscriptionSupportingCard[] {
  return dashboardCards.map((card) => {
    const isOnlyDashcardOfCard =
      dashboardCards.filter(({ id }) => id === card.id).length === 1;
    const dashcard =
      dashcards?.find(
        (dashcard) =>
          dashcard.card_id === card.id &&
          dashcard.dashboard_card_id === card.dashboard_card_id,
      ) ??
      (isOnlyDashcardOfCard
        ? dashcards?.find(
            (dashcard) =>
              dashcard.card_id === card.id &&
              dashcard.dashboard_card_id == null,
          )
        : undefined);
    if (dashcard == null) {
      return card;
    }
    return {
      ...card,
      include_csv: dashcard.include_csv ?? false,
      include_xls: dashcard.include_xls ?? false,
      format_rows: dashcard.format_rows ?? undefined,
      pivot_results: dashcard.pivot_results ?? undefined,
    };
  });
}

/** The notification's dashcards with the attachment options of `cards`. */
export function getNotificationDashcards(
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

function getRequestParameters(parameters: Parameter[]): Parameter[] {
  return parameters.map(
    ({ default: defaultValue, id, name, slug, type, value }) => ({
      default: defaultValue,
      id,
      name,
      slug,
      type,
      value: normalizeParameterValue(type, value),
    }),
  );
}

function getRequestPayload(
  payload: NotificationDashboardPayload,
  dashboardCards: SubscriptionSupportingCard[],
): NotificationDashboardPayload {
  return {
    dashboard_id: payload.dashboard_id,
    parameters: getRequestParameters(payload.parameters ?? []),
    skip_if_empty: payload.skip_if_empty ?? false,
    // the dashboard's cards, so that removed cards, actions and links are left out
    dashboard_subscription_dashcards: getNotificationDashcards(
      getSubscriptionCards(
        dashboardCards,
        payload.dashboard_subscription_dashcards,
      ),
    ),
  };
}

function getRequestRawRecipient(
  recipient: NotificationRecipientRawValue,
  withIds: boolean,
): NotificationRecipientRawValue {
  return {
    ...(withIds && recipient.id != null ? { id: recipient.id } : {}),
    type: recipient.type,
    details: recipient.details,
  };
}

function getRequestRecipient(
  recipient: DashboardNotificationRecipient,
  withIds: boolean,
): DashboardNotificationRecipient {
  if (recipient.type === "notification-recipient/raw-value") {
    return getRequestRawRecipient(recipient, withIds);
  }
  return {
    ...(withIds && recipient.id != null ? { id: recipient.id } : {}),
    type: recipient.type,
    user_id: recipient.user_id,
    details: null,
  };
}

function getRequestHandler(
  handler: DashboardNotificationHandler,
  withIds: boolean,
  keepRecipient: (recipient: DashboardNotificationRecipient) => boolean = () =>
    true,
): DashboardNotificationHandler {
  const common = {
    ...(withIds && handler.id != null ? { id: handler.id } : {}),
    active: handler.active ?? true,
    details: getHandlerDetails(handler.details),
  };
  if (handler.channel_type === "channel/slack") {
    return {
      ...common,
      channel_type: handler.channel_type,
      recipients: (handler.recipients ?? [])
        .filter(keepRecipient)
        .map((recipient) => getRequestRawRecipient(recipient, withIds)),
    };
  }
  return {
    ...common,
    channel_type: handler.channel_type,
    recipients: (handler.recipients ?? [])
      .filter(keepRecipient)
      .map((recipient) => getRequestRecipient(recipient, withIds)),
  };
}

/**
 * The handlers a save sends. A handler the sidebar can't send to is left out,
 * except a saved email handler: it may hold recipients only the server sees,
 * so it is sent back by id, last, without the addresses that aren't valid,
 * and the server keeps it and restores its hidden recipients. A saved Slack
 * handler the caller can't edit is sent back unchanged, last.
 */
function getSavedHandlers(
  handlers: DashboardNotificationHandler[],
  channelSpecs: ChannelSpecs,
): DashboardNotificationHandler[] {
  const validHandlers = handlers.filter((handler) =>
    isHandlerTargetValid(handler, channelSpecs),
  );
  const keptEmailHandlers = handlers.filter(
    (handler) =>
      handler.channel_type === "channel/email" &&
      handler.id != null &&
      !validHandlers.includes(handler),
  );
  const keptSlackHandlers = handlers.filter(
    (handler) =>
      handler.channel_type === "channel/slack" &&
      handler.id != null &&
      channelSpecs.slack == null,
  );
  return [
    ...validHandlers.map((handler) => getRequestHandler(handler, true)),
    ...keptEmailHandlers.map((handler) =>
      getRequestHandler(
        handler,
        true,
        (recipient) =>
          !isShownRecipient(recipient) || isValidEmailRecipient(recipient),
      ),
    ),
    ...keptSlackHandlers.map((handler) => getRequestHandler(handler, true)),
  ];
}

function getRequestSubscription(
  cronSchedule: string,
  savedSubscription: NotificationCronSubscription | undefined,
): NotificationCronSubscription {
  return {
    ...(savedSubscription?.id != null ? { id: savedSubscription.id } : {}),
    type: "notification-subscription/cron",
    event_name: null,
    cron_schedule: cronSchedule,
    ui_display_type: "cron/builder",
  };
}

type SaveRequestOpts = {
  dashboardCards: SubscriptionSupportingCard[];
  channelSpecs: ChannelSpecs;
};

/**
 * The request that saves the draft: an update of the saved notification, with
 * the ids of its subscription, handlers and recipients so that the server
 * updates these rows in place, or the creation of a new one.
 */
export function getSaveRequest(
  { notification, schedule, cron_schedule }: DashboardSubscriptionDraft,
  { dashboardCards, channelSpecs }: SaveRequestOpts,
): CreateDashboardNotificationRequest | UpdateDashboardNotificationRequest {
  const request: CreateDashboardNotificationRequest = {
    payload_type: "notification/dashboard",
    payload: getRequestPayload(notification.payload, dashboardCards),
    handlers: getSavedHandlers(notification.handlers, channelSpecs),
    subscriptions: [
      getRequestSubscription(
        cron_schedule ?? getScheduleCron(schedule),
        notification.subscriptions[0],
      ),
    ],
  };
  return notification.id != null
    ? { ...request, id: notification.id, active: notification.active ?? true }
    : request;
}

/**
 * The request that sends the draft once, unsaved, to `handler` only: without
 * ids, and to the recipients the sidebar shows.
 */
export function getTestSendRequest(
  { notification, schedule }: DashboardSubscriptionDraft,
  handler: DashboardNotificationHandler,
  dashboardCards: SubscriptionSupportingCard[],
): CreateDashboardNotificationRequest {
  return {
    payload_type: "notification/dashboard",
    payload: getRequestPayload(notification.payload, dashboardCards),
    handlers: [getRequestHandler(handler, false, isShownRecipient)],
    subscriptions: [
      getRequestSubscription(getScheduleCron(schedule), undefined),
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
