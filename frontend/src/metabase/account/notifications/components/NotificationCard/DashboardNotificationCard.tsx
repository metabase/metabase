import type { JSX } from "react";
import { useCallback } from "react";
import { t } from "ttag";

import { Link } from "metabase/common/components/Link";
import type { DashboardNotificationListItem } from "metabase/notifications/types";
import {
  canArchive,
  formatCreatorMessage,
  formatSubscriptionSchedule,
  formatTitle,
} from "metabase/notifications/utils";
import { Box, Flex, Icon, Text } from "metabase/ui";
import * as Urls from "metabase/urls";
import type { DashboardNotificationHandler, User } from "metabase-types/api";

import S from "./DashboardNotificationCard.module.css";

type Props = {
  listItem: DashboardNotificationListItem;
  user: User;
  onUnsubscribe: (listItem: DashboardNotificationListItem) => void;
  onArchive: (listItem: DashboardNotificationListItem) => void;
  isEditable: boolean;
};

export const DashboardNotificationCard = ({
  listItem,
  user,
  isEditable,
  onUnsubscribe,
  onArchive,
}: Props): JSX.Element => {
  const { item } = listItem;
  const hasArchive = canArchive(item, user);
  const hasUnsubscribe = !hasArchive && item.caller_is_recipient !== false;
  const dashboardLink = Urls.dashboard({ id: item.payload.dashboard_id });
  const subscription = item.subscriptions[0];
  const schedule = subscription
    ? formatSubscriptionSchedule(subscription)
    : null;

  const onUnsubscribeClick = useCallback(() => {
    onUnsubscribe(listItem);
  }, [listItem, onUnsubscribe]);

  const onArchiveClick = useCallback(() => {
    onArchive(listItem);
  }, [listItem, onArchive]);

  return (
    <Flex
      className={S.root}
      align="center"
      px="xl"
      py="lg"
      bg="background_page-primary"
    >
      <Box flex="1 1 auto">
        <Link variant="brandBold" to={dashboardLink}>
          {formatTitle(listItem)}
        </Link>
        <Flex wrap="wrap" mt="xxs">
          {item.handlers.map((handler, index) => (
            <Text
              key={index}
              component="span"
              className={S.message}
              c="text-secondary"
              fz="sm"
              lh="0.875rem"
            >
              {getHandlerMessage(handler, schedule)}
            </Text>
          ))}
          <Text
            component="span"
            className={S.message}
            c="text-secondary"
            fz="sm"
            lh="0.875rem"
            data-server-date
          >
            {formatCreatorMessage(item, user.id)}
          </Text>
        </Flex>
      </Box>

      {isEditable && hasUnsubscribe && (
        <Icon
          className={S.icon}
          name="close"
          size={16}
          c="text-secondary"
          tooltip={t`Unsubscribe`}
          onClick={onUnsubscribeClick}
        />
      )}
      {isEditable && hasArchive && (
        <Icon
          className={S.icon}
          name="close"
          size={16}
          c="text-secondary"
          tooltip={t`Delete`}
          onClick={onArchiveClick}
        />
      )}
    </Flex>
  );
};

const getHandlerMessage = (
  handler: DashboardNotificationHandler,
  schedule: string | null,
): string => {
  if (handler.channel_type === "channel/email") {
    return schedule ? t`Emailed ${schedule}` : t`Emailed`;
  }

  const channels = (handler.recipients ?? [])
    .map((recipient) => recipient.details.value)
    .join(", ");

  if (schedule && channels) {
    return t`Slack’d ${schedule} to ${channels}`;
  }
  if (channels) {
    return t`Slack’d to ${channels}`;
  }
  return schedule ? t`Slack’d ${schedule}` : t`Slack’d`;
};
