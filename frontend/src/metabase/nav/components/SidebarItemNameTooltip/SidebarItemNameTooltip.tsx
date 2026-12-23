import { type ReactElement, cloneElement } from "react";

import { Tooltip } from "metabase/ui";

import { isLongSidebarItemName } from "../../utils";

type SidebarItemNameTooltipProps = {
  itemName: string;
  openDelay?: number;
  children: ReactElement<{ "aria-describedby"?: string }>;
};

/**
 * Shows the full name of an item with a long name, which `SidebarItemName`
 * truncates, and renders just `children` for any other name. Wrap the element
 * that takes keyboard focus, so the tooltip also opens on focus.
 */
export function SidebarItemNameTooltip({
  itemName,
  openDelay,
  children,
}: SidebarItemNameTooltipProps) {
  if (!isLongSidebarItemName(itemName)) {
    return children;
  }
  return (
    <Tooltip label={itemName} withArrow maw="65ch" openDelay={openDelay}>
      {/* The tooltip repeats the accessible name, so it mustn't also describe it. */}
      {cloneElement(children, { "aria-describedby": undefined })}
    </Tooltip>
  );
}
