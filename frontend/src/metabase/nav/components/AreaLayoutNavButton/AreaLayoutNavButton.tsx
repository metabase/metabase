import { Button, FixedSizeIcon, Tooltip } from "metabase/ui";
import type { IconName } from "metabase-types/api";

import { AREA_LAYOUT_TOOLTIP_OPEN_DELAY } from "../../constants";

type AreaLayoutNavButtonProps = {
  label: string;
  icon: IconName;
  showLabel: boolean;
  onClick: () => void;
};

/**
 * An action in the nav, sitting alongside the [[AreaLayoutTab]]s but not one of them:
 * it goes nowhere, so it is a button and never reads as the current page.
 */
export function AreaLayoutNavButton({
  label,
  icon,
  showLabel,
  onClick,
}: AreaLayoutNavButtonProps) {
  return (
    <Tooltip
      label={label}
      position="right"
      openDelay={AREA_LAYOUT_TOOLTIP_OPEN_DELAY}
      disabled={showLabel}
    >
      <Button
        variant="filled"
        size="md"
        fullWidth
        // Collapsed, this button sets the nav rail's width, so it takes the
        // [[AreaLayoutTab]]s' 32px box rather than a button's taller, wider one.
        h={showLabel ? undefined : "xxl"}
        p={showLabel ? undefined : "sm"}
        leftSection={<FixedSizeIcon name={icon} display="block" />}
        onClick={onClick}
        aria-label={label}
      >
        {showLabel && label}
      </Button>
    </Tooltip>
  );
}
