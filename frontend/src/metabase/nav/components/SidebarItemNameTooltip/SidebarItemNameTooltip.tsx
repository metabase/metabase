import { type ReactElement, cloneElement } from "react";

import { Tooltip } from "metabase/ui";

import { isLongSidebarItemName } from "../../utils";

interface SidebarItemNameTooltipProps {
  itemName: string;
  children: ReactElement<{ "aria-describedby"?: string }>;
}

/**
 * Shows the full name of an item with a long name, which `SidebarItemName`
 * truncates, and renders just `children` for any other name. Wrap the element
 * that takes keyboard focus, so the tooltip also opens on focus.
 */
export function SidebarItemNameTooltip({
  itemName,
  children,
}: SidebarItemNameTooltipProps) {
  if (!isLongSidebarItemName(itemName)) {
    return children;
  }
  return (
    <Tooltip label={itemName} withArrow maw="65ch">
      {/* The tooltip repeats the accessible name, so it mustn't also describe it. */}
      {cloneElement(children, { "aria-describedby": undefined })}
    </Tooltip>
  );
}
