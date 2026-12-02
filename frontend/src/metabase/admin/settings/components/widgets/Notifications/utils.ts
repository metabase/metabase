import { msgid, ngettext, t } from "ttag";

import type {
  NotificationChannel,
  NotificationChannelUsageInfo,
} from "metabase-types/api";

import type { WebhookFormProps } from "./WebhookForm";

/**
 * The message of the confirmation before a webhook is deleted: which alerts lose it, which of them stop, and how many
 * dashboard subscriptions send to it. Without `usageInfo`, when the counts could not be loaded, it says what happens
 * in general.
 */
export const getDeleteWebhookMessage = (
  usageInfo: NotificationChannelUsageInfo | undefined,
): string => {
  const cannotUndo = t`You can't undo this.`;

  if (usageInfo === undefined) {
    return `${t`Alerts and dashboard subscriptions that send only to this webhook will stop.`} ${cannotUndo}`;
  }

  const {
    notifications,
    notifications_with_no_other_destination: stoppingNotifications,
    dashboard_subscriptions: dashboardSubscriptions,
  } = usageInfo;

  if (notifications === 0 && dashboardSubscriptions === 0) {
    return `${t`No alerts or dashboard subscriptions send to this webhook.`} ${cannotUndo}`;
  }

  const sentences = [
    notifications > 0 &&
      ngettext(
        msgid`This webhook will be removed from ${notifications} alert.`,
        `This webhook will be removed from ${notifications} alerts.`,
        notifications,
      ),
    stoppingNotifications > 0 &&
      ngettext(
        msgid`${stoppingNotifications} alert has no other destination and will stop.`,
        `${stoppingNotifications} alerts have no other destination and will stop.`,
        stoppingNotifications,
      ),
    dashboardSubscriptions > 0 &&
      ngettext(
        msgid`${dashboardSubscriptions} dashboard subscription sends to this webhook. It will stop if it has no other destination.`,
        `${dashboardSubscriptions} dashboard subscriptions send to this webhook. Those with no other destination will stop.`,
        dashboardSubscriptions,
      ),
    cannotUndo,
  ];

  return sentences.filter(Boolean).join(" ");
};

export const buildAuthInfo = (
  form: WebhookFormProps,
): Record<string, string> => {
  const { "fe-form-type": authType } = form;
  if (authType === "basic") {
    const { "auth-username": username, "auth-password": password } = form;
    return { Authorization: `Basic ${btoa(`${username}:${password}`)}` };
  } else if (authType === "bearer") {
    return { Authorization: `Bearer ${form["auth-info-value"]}` };
  } else if (authType === "api-key") {
    const { "auth-info-key": key, "auth-info-value": value } = form;
    if (key && value) {
      return { [key]: value };
    }
  }

  return {};
};

export const channelToForm = ({ details }: NotificationChannel) => {
  const { "fe-form-type": authType, "auth-info": authInfo } = details;

  if (authType === "bearer") {
    const token = authInfo?.["Authorization"];
    return { "auth-info-value": token?.match(/Bearer (.*)/)?.[1] || "" };
  }
  if (authType === "basic") {
    const info = authInfo?.["Authorization"];
    const encoded = info?.match(/Basic (.*)/)?.[1];

    if (encoded) {
      const decoded = atob(encoded);
      const [_match, username, password] = decoded.match(/(.*):(.*)/) || [];

      if (username && password) {
        return {
          "auth-username": username,
          "auth-password": password,
        };
      }
    }
  }
  if (authType === "api-key" && authInfo) {
    const key = Object.keys(authInfo)[0];

    return { "auth-info-key": key, "auth-info-value": authInfo[key] };
  }
};
