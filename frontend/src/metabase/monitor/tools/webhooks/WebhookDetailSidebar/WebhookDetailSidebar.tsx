import { t } from "ttag";

import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { Flex, Stack, Text, Title } from "metabase/ui";

import type { Webhook, WebhookId } from "../types";

import { RecentDeliveries } from "./RecentDeliveries";
import { SidebarHeader } from "./SidebarHeader";
import S from "./WebhookDetailSidebar.module.css";
import { WebhookDetails } from "./WebhookDetails";

type WebhookDetailSidebarProps = {
  /** `undefined` while the list loads, and when no webhook has the URL's ID */
  webhook: Webhook | undefined;
  isLoading: boolean;
  error: unknown;
  prevWebhookId: WebhookId | undefined;
  nextWebhookId: WebhookId | undefined;
  onNavigate: (id: WebhookId) => void;
  onToggleActive: (webhook: Webhook) => void;
  onDelete: (webhook: Webhook) => void;
  onClose: () => void;
};

export const WebhookDetailSidebar = ({
  webhook,
  isLoading,
  error,
  prevWebhookId,
  nextWebhookId,
  onNavigate,
  onToggleActive,
  onDelete,
  onClose,
}: WebhookDetailSidebarProps) => (
  <Flex
    className={S.sidebar}
    direction="column"
    h="100%"
    flex="1 1 auto"
    miw={0}
    bg="background_page-primary"
    data-testid="webhook-detail-sidebar"
  >
    <Stack className={S.body} flex="1 1 auto" mih={0} p="xl" gap="xl">
      <SidebarHeader
        webhook={webhook}
        prevWebhookId={prevWebhookId}
        nextWebhookId={nextWebhookId}
        onNavigate={onNavigate}
        onToggleActive={onToggleActive}
        onDelete={onDelete}
        onClose={onClose}
      />
      <LoadingAndErrorWrapper loading={isLoading} error={error} noWrapper>
        {webhook ? (
          <>
            <Stack gap={0}>
              <Text size="sm" c="text-secondary">
                {t`Webhook`}
              </Text>
              <Title order={3} c="text-primary" className={S.breakAnywhere}>
                {webhook.name}
              </Title>
            </Stack>
            <WebhookDetails webhook={webhook} />
            <RecentDeliveries webhookId={webhook.id} />
          </>
        ) : (
          <Text c="text-secondary">{t`This webhook no longer exists.`}</Text>
        )}
      </LoadingAndErrorWrapper>
    </Stack>
  </Flex>
);
