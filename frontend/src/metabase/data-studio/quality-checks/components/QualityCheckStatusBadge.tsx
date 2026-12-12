import { Badge, type BadgeColor } from "metabase/ui";

import type { QualityCheckStatus } from "../types";
import { getCheckStatusLabel } from "../utils";

const BADGE_COLORS = {
  passed: "positive",
  failed: "negative",
  warning: "warning",
  never_run: "neutral",
} as const satisfies Record<QualityCheckStatus, BadgeColor>;

type QualityCheckStatusBadgeProps = {
  status: QualityCheckStatus;
};

export function QualityCheckStatusBadge({
  status,
}: QualityCheckStatusBadgeProps) {
  return (
    <Badge color={BADGE_COLORS[status]} variant="light">
      {getCheckStatusLabel(status)}
    </Badge>
  );
}
