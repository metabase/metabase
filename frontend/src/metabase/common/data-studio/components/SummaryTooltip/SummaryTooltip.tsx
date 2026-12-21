import type { ReactElement } from "react";

import { Box, Group, Stack, Tooltip } from "metabase/ui";

import S from "./SummaryTooltip.module.css";
import type { SummaryTooltipRow } from "./types";

// Long enough that moving the pointer across a list doesn't flash tooltips
const OPEN_DELAY_MS = 300;

interface SummaryTooltipProps {
  rows: SummaryTooltipRow[];
  /** One element that can hold a ref */
  children: ReactElement;
}

/**
 * A tooltip that breaks a summarized cell down into label and value rows,
 * such as the owners behind "3 owners".
 */
export function SummaryTooltip({ rows, children }: SummaryTooltipProps) {
  return (
    <Tooltip
      openDelay={OPEN_DELAY_MS}
      label={
        <Stack gap={2}>
          {rows.map(({ key, label, value }) => (
            <Group key={key} justify="space-between" gap="lg" wrap="nowrap">
              <Box>{label}</Box>
              <Box className={S.value}>{value}</Box>
            </Group>
          ))}
        </Stack>
      }
    >
      {children}
    </Tooltip>
  );
}
