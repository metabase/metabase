// PROTOTYPE: a visibility layer as a gray pill with the layer's icon and text colour.
import type { ReactNode } from "react";

import { DATA_LAYER_ICONS } from "metabase/metadata/utils/data-layer";
import { Badge, Icon } from "metabase/ui";
import type { TableDataLayer } from "metabase-types/api";

// Gray, purple, blue
const TEXT_COLORS = {
  hidden: "text-secondary",
  internal: "core-filter",
  final: "text-brand-strong",
} as const;

interface DataLayerBadgeProps {
  /** Omit for a value that spans layers ("Mixed"): gray, no icon */
  layer?: TableDataLayer;
  children: ReactNode;
  "data-testid"?: string;
}

export function DataLayerBadge({
  layer,
  children,
  "data-testid": testId,
}: DataLayerBadgeProps) {
  return (
    <Badge
      variant="light"
      bg="background_surface-secondary"
      c={TEXT_COLORS[layer ?? "hidden"]}
      size="sm"
      leftSection={layer && <Icon name={DATA_LAYER_ICONS[layer]} size={12} />}
      data-testid={testId}
    >
      {children}
    </Badge>
  );
}
