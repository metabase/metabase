import { match } from "ts-pattern";
import { t } from "ttag";

import { Badge, Box, Stack, Tooltip } from "metabase/ui";
import type { HttpActionStatus } from "metabase-types/api";

type HttpActionStatusBadgeProps = {
  status: HttpActionStatus;
};

export function HttpActionStatusBadge({
  status: { status, reasons },
}: HttpActionStatusBadgeProps) {
  const [color, label] = match(status)
    .with("ok", () => ["positive", t`OK`] as const)
    .with("needs-setup", () => ["warning", t`Needs setup`] as const)
    .with("broken", () => ["negative", t`Broken`] as const)
    .exhaustive();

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
      <Badge variant="light" color={color}>
        {label}
      </Badge>
    </Tooltip>
  );
}
