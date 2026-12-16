import type { ReactNode } from "react";

import type { TableCardProps } from "metabase/common/components/PrototypeBar/use-table-card-props";
import { Card } from "metabase/ui";

type MonitorTableCardProps = {
  children: ReactNode;
  "aria-busy"?: boolean;
  "data-testid": string;
  /** PROTOTYPE: overrides the border, radius and shadow of the card. */
  cardProps?: TableCardProps;
};

export const MonitorTableCard = ({
  children,
  "aria-busy": ariaBusy,
  "data-testid": dataTestId,
  cardProps,
}: MonitorTableCardProps) => (
  <Card
    flex="0 1 auto"
    mih={0}
    p={0}
    pos="relative"
    withBorder
    aria-busy={ariaBusy}
    data-testid={dataTestId}
    {...cardProps}
  >
    {children}
  </Card>
);
