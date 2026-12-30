import type { ReactNode } from "react";
import { t } from "ttag";

import { Tooltip } from "metabase/ui";

type UnsupportedTooltipProps = {
  children: ReactNode;
};

export function UnsupportedTooltip({ children }: UnsupportedTooltipProps) {
  return (
    <Tooltip label={t`Not supported for this database`} position="left">
      {children}
    </Tooltip>
  );
}
