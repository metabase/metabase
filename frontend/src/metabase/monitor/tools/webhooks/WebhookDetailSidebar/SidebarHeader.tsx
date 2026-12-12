import { t } from "ttag";

import { SidebarNavButton } from "metabase/common/components/DetailSidebar";
import { ActionIcon, Flex, Group, Icon, Menu, Tooltip } from "metabase/ui";

import type { Webhook, WebhookId } from "../types";

type SidebarHeaderProps = {
  webhook: Webhook | undefined;
  prevWebhookId: WebhookId | undefined;
  nextWebhookId: WebhookId | undefined;
  onNavigate: (id: WebhookId) => void;
  onToggleActive: (webhook: Webhook) => void;
  onDelete: (webhook: Webhook) => void;
  onClose: () => void;
};

export const SidebarHeader = ({
  webhook,
  prevWebhookId,
  nextWebhookId,
  onNavigate,
  onToggleActive,
  onDelete,
  onClose,
}: SidebarHeaderProps) => (
  <Flex justify="space-between" align="center">
    <Group gap="sm">
      <SidebarNavButton
        direction="previous"
        label={t`Previous webhook`}
        disabled={prevWebhookId === undefined}
        onClick={() => prevWebhookId !== undefined && onNavigate(prevWebhookId)}
      />
      <SidebarNavButton
        direction="next"
        label={t`Next webhook`}
        disabled={nextWebhookId === undefined}
        onClick={() => nextWebhookId !== undefined && onNavigate(nextWebhookId)}
      />
    </Group>
    <Group gap="sm">
      {webhook && (
        <Menu position="bottom-end">
          <Menu.Target>
            <Tooltip label={t`More actions`}>
              <ActionIcon
                variant="subtle"
                size="lg"
                aria-label={t`More actions`}
              >
                <Icon name="ellipsis" />
              </ActionIcon>
            </Tooltip>
          </Menu.Target>
          <Menu.Dropdown>
            <Menu.Item
              leftSection={<Icon name={webhook.active ? "pause" : "play"} />}
              onClick={() => onToggleActive(webhook)}
            >
              {webhook.active ? t`Pause webhook` : t`Resume webhook`}
            </Menu.Item>
            <Menu.Item
              c="feedback-negative"
              leftSection={<Icon name="trash" />}
              onClick={() => onDelete(webhook)}
            >
              {t`Delete webhook`}
            </Menu.Item>
          </Menu.Dropdown>
        </Menu>
      )}
      <Tooltip label={t`Close`}>
        <ActionIcon
          variant="subtle"
          size="lg"
          aria-label={t`Close`}
          onClick={onClose}
        >
          <Icon name="close" />
        </ActionIcon>
      </Tooltip>
    </Group>
  </Flex>
);
