import { t } from "ttag";

import {
  DetailsRow,
  DetailsTable,
  SidebarSection,
} from "metabase/common/components/DetailSidebar";
import { dayjs } from "metabase/dayjs";
import { formatRelativeDate } from "metabase/monitor/tools/notifications/NotificationsAdminPage/utils";
import { Badge, Flex, Loader, Stack, Text, Tooltip } from "metabase/ui";

import { useMockWebhookDeliveries } from "../mocks/use-mock-webhooks";
import type { WebhookDelivery, WebhookId } from "../types";

import S from "./WebhookDetailSidebar.module.css";

type RecentDeliveriesProps = {
  webhookId: WebhookId;
};

export const RecentDeliveries = ({ webhookId }: RecentDeliveriesProps) => {
  const { data: deliveries, isLoading } = useMockWebhookDeliveries(webhookId);

  return (
    <SidebarSection title={t`Recent deliveries`}>
      <DetailsTable>
        {isLoading && (
          <Flex align="center" justify="center" py="xl">
            <Loader size="sm" />
          </Flex>
        )}
        {deliveries?.length === 0 && (
          <DetailsRow label={t`No deliveries yet`} spanLabel />
        )}
        {deliveries?.map((delivery) => (
          <DeliveryRow key={delivery.id} delivery={delivery} />
        ))}
      </DetailsTable>
    </SidebarSection>
  );
};

type DeliveryRowProps = {
  delivery: WebhookDelivery;
};

const DeliveryRow = ({ delivery }: DeliveryRowProps) => {
  const isFailing = delivery.status === "failing";

  return (
    <Flex align="center" justify="space-between" px="lg" py="sm" gap="sm">
      <Stack gap="xxs" miw={0}>
        <Tooltip label={dayjs(delivery.at).fromNow()}>
          <Text size="md" c="text-primary" component="span">
            {formatRelativeDate(delivery.at)}
          </Text>
        </Tooltip>
        {delivery.error !== null && (
          <Text size="sm" c="text-secondary" className={S.breakAnywhere}>
            {delivery.error}
          </Text>
        )}
      </Stack>
      <Badge color={isFailing ? "negative" : "positive"} variant="light">
        {isFailing ? t`Failed` : t`Successful`}
      </Badge>
    </Flex>
  );
};
