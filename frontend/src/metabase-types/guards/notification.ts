import type { Notification } from "metabase-types/api";

type WithPayloadType = Pick<Notification, "payload_type">;

export const isCardNotification = <T extends WithPayloadType>(
  notification: T,
): notification is Extract<T, { payload_type: "notification/card" }> =>
  notification.payload_type === "notification/card";

export const isDashboardNotification = <T extends WithPayloadType>(
  notification: T,
): notification is Extract<T, { payload_type: "notification/dashboard" }> =>
  notification.payload_type === "notification/dashboard";
