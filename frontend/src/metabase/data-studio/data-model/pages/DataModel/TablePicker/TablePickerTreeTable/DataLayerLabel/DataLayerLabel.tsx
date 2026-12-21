import type { ReactNode } from "react";

import { DATA_LAYER_ICONS } from "metabase/metadata/utils/data-layer";
import { Box, Group, Icon } from "metabase/ui";
import type { TableDataLayer } from "metabase-types/api";

interface DataLayerLabelProps {
  /** Omit for a value that spans several layers, such as "Mixed": no icon */
  layer?: TableDataLayer;
  children: ReactNode;
  "data-testid"?: string;
}

/** A visibility layer as its icon and a label. */
export function DataLayerLabel({
  layer,
  children,
  "data-testid": testId,
}: DataLayerLabelProps) {
  return (
    <Group gap="sm" wrap="nowrap" data-testid={testId}>
      {layer && <Icon name={DATA_LAYER_ICONS[layer]} c="text-secondary" />}
      <Box>{children}</Box>
    </Group>
  );
}
