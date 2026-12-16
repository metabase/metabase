import type { ReactNode } from "react";

import { DATA_LAYER_ICONS } from "metabase/metadata/utils/data-layer";
import { Badge, Icon } from "metabase/ui";
import type { ColorName } from "metabase/ui/colors/types";
import type { TableDataLayer } from "metabase-types/api";

const LAYER_COLORS: Record<TableDataLayer, ColorName> = {
  hidden: "text-secondary",
  internal: "core-filter",
  final: "text-brand-strong",
};

const MIXED_LAYERS_COLOR: ColorName = "text-secondary";

interface DataLayerBadgeProps {
  /** Omit for a value that spans several layers, such as "Mixed" */
  layer?: TableDataLayer;
  children: ReactNode;
  "data-testid"?: string;
}

/** A visibility layer as a pill, in the layer's color and with its icon. */
export function DataLayerBadge({
  layer,
  children,
  "data-testid": testId,
}: DataLayerBadgeProps) {
  return (
    <Badge
      variant="light"
      bg="background_surface-secondary"
      c={layer ? LAYER_COLORS[layer] : MIXED_LAYERS_COLOR}
      size="sm"
      leftSection={layer && <Icon name={DATA_LAYER_ICONS[layer]} size={12} />}
      data-testid={testId}
    >
      {children}
    </Badge>
  );
}
