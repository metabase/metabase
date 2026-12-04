import { match } from "ts-pattern";
import { t } from "ttag";

import { Badge, Box, Stack, Tooltip } from "metabase/ui";
import type {
  HttpActionStatus,
  HttpActionStatusValue,
} from "metabase-types/api";

const STATUS_COLORS = {
  ok: "positive",
  "needs-setup": "warning",
  broken: "negative",
} as const satisfies Record<HttpActionStatusValue, string>;

function getStatusLabel(status: HttpActionStatusValue) {
  return match(status)
    .with("ok", () => t`OK`)
    .with("needs-setup", () => t`Needs setup`)
    .with("broken", () => t`Broken`)
    .exhaustive();
}

type HttpActionStatusBadgeProps = {
  status: HttpActionStatus;
};

export function HttpActionStatusBadge({
  status: { status, reasons },
}: HttpActionStatusBadgeProps) {
  return (
    <Tooltip
      label={
        <Stack gap="xs">
          {reasons.map((reason) => (
            <Box key={reason}>{reason}</Box>
          ))}
        </Stack>
      }
      disabled={reasons.length === 0}
      multiline
      maw={320}
    >
      <Badge variant="light" color={STATUS_COLORS[status]}>
        {getStatusLabel(status)}
      </Badge>
    </Tooltip>
  );
}
