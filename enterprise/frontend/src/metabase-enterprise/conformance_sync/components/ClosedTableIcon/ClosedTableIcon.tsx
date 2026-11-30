import { t } from "ttag";

import type { ConformanceClosedTableIconProps } from "metabase/plugins";
import { FixedSizeIcon } from "metabase/ui";

/** A small lock after the name of a closed partition. Renders nothing for an open table. */
export function ClosedTableIcon({ table }: ConformanceClosedTableIconProps) {
  if (table.closed_at == null) {
    return null;
  }

  return (
    <FixedSizeIcon
      name="lock"
      size={12}
      c="text-secondary"
      aria-label={t`Closed partition`}
      tooltip={t`Closed partition`}
      ml="xs"
      display="inline-block"
      style={{ verticalAlign: "middle" }}
    />
  );
}
