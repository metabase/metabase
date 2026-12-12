import { t } from "ttag";

import { Badge } from "metabase/ui";

type WebhookStatusBadgeProps = {
  isActive: boolean;
};

export const WebhookStatusBadge = ({ isActive }: WebhookStatusBadgeProps) => (
  <Badge variant="light" color={isActive ? "positive" : "neutral"}>
    {isActive ? t`Active` : t`Paused`}
  </Badge>
);
