import type {
  AdminNotification,
  AdminNotificationDetail,
  NotificationChannelType,
  NotificationId,
  NotificationRunSummary,
  NotificationTickSendEntry,
  TaskRunEntityType,
  TaskRunType,
} from "metabase-types/api";

export type SidebarProps = {
  notificationId: NotificationId;
  notificationSummary: AdminNotification | undefined;
  isBulkLoading: boolean;
  prevNotificationId: NotificationId | undefined;
  nextNotificationId: NotificationId | undefined;
  onClose: () => void;
  onDelete: (notification: AdminNotification) => void;
};

export type SidebarHeaderProps = {
  isBulkLoading: boolean;
  notificationId: NotificationId;
  notification: AdminNotification | undefined;
  prevNotificationId: NotificationId | undefined;
  nextNotificationId: NotificationId | undefined;
  isQuestionLoading: boolean;
  onClose: () => void;
  onDelete: (notification: AdminNotification) => void;
  onEdit: () => void;
};

export type ChannelAvatarProps = {
  channel: NotificationChannelType;
  bordered: boolean;
};

export type DetailsSectionProps = {
  notification: AdminNotification;
  emailRecipientCount: number;
  slackChannelCount: number;
  webhookCount: number;
};

export type NotificationRunTarget = {
  runType: TaskRunType;
  entityType: TaskRunEntityType;
  entityId?: number;
};

export type NotificationRunSummaryLogProps = {
  title: string;
  runs: (NotificationRunSummary | NotificationTickSendEntry)[] | undefined;
  isLoading: boolean;
  runTarget: NotificationRunTarget;
  onViewAllClick: () => void;
};

export type SidebarBodyProps = {
  notification: AdminNotification;
  isDetailFetching: boolean;
  detail: AdminNotificationDetail | undefined;
};
