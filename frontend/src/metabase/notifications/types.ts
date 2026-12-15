import type {
  CardNotification,
  DashboardSubscription,
} from "metabase-types/api";

export type NotificationType = "alert" | "pulse";

export type DashboardSubscriptionListItem = {
  item: DashboardSubscription;
  type: "pulse";
};

export type QuestionNotificationListItem = {
  item: CardNotification;
  type: "question-notification";
};

export type NotificationListItem =
  | DashboardSubscriptionListItem
  | QuestionNotificationListItem;
