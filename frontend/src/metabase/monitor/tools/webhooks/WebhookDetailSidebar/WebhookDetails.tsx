import { t } from "ttag";

import { DateTime } from "metabase/common/components/DateTime";
import {
  DetailsRow,
  DetailsTable,
  SidebarSection,
} from "metabase/common/components/DetailSidebar";
import { NotificationSummary } from "metabase/monitor/tools/notifications/NotificationSummary";
import { Text } from "metabase/ui";

import { WebhookStatusBadge } from "../WebhookStatusBadge";
import type { Webhook } from "../types";

import S from "./WebhookDetailSidebar.module.css";

type WebhookDetailsProps = {
  webhook: Webhook;
};

export const WebhookDetails = ({ webhook }: WebhookDetailsProps) => (
  <SidebarSection title={t`Details`}>
    <DetailsTable>
      <DetailsRow
        label={t`URL`}
        value={
          <Text size="md" c="text-primary" className={S.breakAnywhere}>
            {webhook.url}
          </Text>
        }
      />
      <DetailsRow
        label={t`Status`}
        value={<WebhookStatusBadge isActive={webhook.active} />}
      />
      <DetailsRow
        label={t`Created by`}
        value={
          webhook.creator.is_active
            ? webhook.creator.common_name
            : t`${webhook.creator.common_name} (deactivated)`
        }
      />
      <DetailsRow
        label={t`Created`}
        value={
          <Text size="md" c="text-primary">
            <DateTime value={webhook.created_at} unit="day" />
          </Text>
        }
      />
      <DetailsRow
        label={t`Last delivery`}
        value={
          <NotificationSummary run={webhook.last_delivery} isCompact={false} />
        }
      />
    </DetailsTable>
  </SidebarSection>
);
