import { t } from "ttag";

import { SidebarNavButton } from "metabase/common/components/DetailSidebar";
import { useDispatch } from "metabase/redux";
import { addUndo } from "metabase/redux/undo";
import { useNavigate } from "metabase/router";
import {
  ActionIcon,
  Flex,
  Group,
  Icon,
  Loader,
  Menu,
  Stack,
  Text,
  Title,
} from "metabase/ui";
import * as Urls from "metabase/urls";
import type { NotificationId } from "metabase-types/api";
import { isCardNotification } from "metabase-types/guards";

import {
  trackAlertsManagementAlertOpened,
  trackAlertsManagementLinkCopied,
} from "../analytics";

import { ChannelAvatarStack } from "./ChannelAvatarStack";
import type { SidebarHeaderProps } from "./types";

export const SidebarHeader = ({
  isBulkLoading,
  notificationId,
  notification,
  prevNotificationId,
  nextNotificationId,
  isQuestionLoading,
  onClose,
  onDelete,
  onEdit,
}: SidebarHeaderProps) => {
  const cardPayload =
    notification && isCardNotification(notification)
      ? notification.payload
      : null;
  const cardName = cardPayload?.card?.name ?? t`Untitled question`;
  const dispatch = useDispatch();
  const navigate = useNavigate();
  const isEditDisabled =
    notification == null || isQuestionLoading || isBulkLoading;

  const handleCopyLink = async () => {
    const url = `${window.location.origin}${Urls.monitorNotificationDetail(notificationId)}`;
    await navigator.clipboard.writeText(url);
    trackAlertsManagementLinkCopied(notificationId);
    dispatch(addUndo({ message: t`Link copied to clipboard` }));
  };

  const handleNavigate = (id: NotificationId | undefined) => {
    if (id !== undefined) {
      trackAlertsManagementAlertOpened(id, "sidebar_navigation");
      navigate(Urls.monitorNotificationDetail(id));
    }
  };

  return (
    <Stack gap="xl">
      <Flex justify="space-between" align="center">
        <Group gap="sm">
          <SidebarNavButton
            direction="previous"
            label={t`Previous alert`}
            disabled={prevNotificationId === undefined}
            onClick={() => handleNavigate(prevNotificationId)}
          />
          <SidebarNavButton
            direction="next"
            label={t`Next alert`}
            disabled={nextNotificationId === undefined}
            onClick={() => handleNavigate(nextNotificationId)}
          />
        </Group>
        <Group gap="sm">
          <Menu position="bottom-end" withinPortal>
            <Menu.Target>
              <ActionIcon
                variant="subtle"
                aria-label={t`More actions`}
                size="lg"
                disabled={isBulkLoading}
              >
                <Icon name="ellipsis" />
              </ActionIcon>
            </Menu.Target>
            <Menu.Dropdown>
              <Menu.Item
                leftSection={<Icon name="link" />}
                onClick={handleCopyLink}
              >
                {t`Copy link to clipboard`}
              </Menu.Item>
              {notification?.active && (
                <Menu.Item
                  c="feedback-negative"
                  leftSection={<Icon name="trash" />}
                  onClick={() => onDelete(notification)}
                >
                  {t`Delete alert`}
                </Menu.Item>
              )}
            </Menu.Dropdown>
          </Menu>
          <ActionIcon
            variant="subtle"
            aria-label={t`Edit`}
            size="lg"
            disabled={isEditDisabled}
            onClick={!isEditDisabled ? onEdit : undefined}
          >
            {isQuestionLoading ? <Loader size="sm" /> : <Icon name="pencil" />}
          </ActionIcon>
          <ActionIcon
            variant="subtle"
            aria-label={t`Close`}
            size="lg"
            onClick={onClose}
          >
            <Icon name="close" />
          </ActionIcon>
        </Group>
      </Flex>

      {notification && (
        <Flex align="center" gap="sm">
          <ChannelAvatarStack handlers={notification.handlers} />
          <Stack gap={0}>
            <Text size="sm" c="text-secondary">
              {t`Alert ${notification.id}`}
            </Text>
            <Title order={3} c="text-primary">
              {cardName}
            </Title>
          </Stack>
        </Flex>
      )}
    </Stack>
  );
};
