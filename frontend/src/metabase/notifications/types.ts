import type {
  CardNotification,
  DashboardNotification,
} from "metabase-types/api";

export type NotificationType = "alert" | "pulse";

export type DashboardNotificationListItem = {
  item: DashboardNotification;
  type: "dashboard-notification";
};

export type QuestionNotificationListItem = {
  item: CardNotification;
  type: "question-notification";
};

export type NotificationListItem =
  | DashboardNotificationListItem
  | QuestionNotificationListItem;
