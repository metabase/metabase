import type {
  CardNotification,
  DashboardNotification,
  Notification,
} from "metabase-types/api";

export const isCardNotification = (
  notification: Notification,
): notification is CardNotification =>
  notification.payload_type === "notification/card";

export const isDashboardNotification = (
  notification: Notification,
): notification is DashboardNotification =>
  notification.payload_type === "notification/dashboard";
