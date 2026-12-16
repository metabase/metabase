import {
  Badge as MantineBadge,
  type BadgeProps as MantineBadgeProps,
} from "@mantine/core";
import { type ComponentPropsWithoutRef, forwardRef } from "react";

import type { WhitelabelColorKey } from "metabase/ui/colors/constants/whitelabel-colors";

export type BadgeColor =
  | "neutral"
  | "brand"
  | "negative"
  | "warning"
  | "positive";

/**
 * Chart palette colors for badges that tell apart distinct values (categories,
 * profiles, types). Leaves out accent1 (green) and accent3 (red), which read as
 * success and failure.
 */
export const BADGE_CATEGORY_COLORS = [
  "accent0",
  "accent2",
  "accent4",
  "accent5",
  "accent6",
  "accent7",
] as const;

export type BadgeCategoryColor = (typeof BADGE_CATEGORY_COLORS)[number];

/**
 * Gives each distinct value in a list its own category color. Values are
 * sorted first, so a value keeps its color when the list is re-sorted. Colors
 * repeat only past six distinct values.
 */
export function getBadgeCategoryColors(
  values: Iterable<string>,
): Map<string, BadgeCategoryColor> {
  const distinct = [...new Set(values)].sort();
  return new Map(
    distinct.map((value, index) => [
      value,
      BADGE_CATEGORY_COLORS[index % BADGE_CATEGORY_COLORS.length],
    ]),
  );
}

export interface BadgeProps
  extends
    Omit<MantineBadgeProps, "color">,
    Omit<ComponentPropsWithoutRef<"div">, keyof MantineBadgeProps | "color"> {
  color?: BadgeColor | BadgeCategoryColor | WhitelabelColorKey;
  /** Render as a small solid dot. Used as a status indicator. */
  indicator?: boolean;
}

export const Badge = forwardRef<HTMLDivElement, BadgeProps>(function Badge(
  {
    color = "neutral",
    size = "sm",
    variant = "light",
    indicator,
    children,
    ...props
  },
  ref,
) {
  return (
    <MantineBadge
      // we're overloading `color` prop with custom values, based on which
      // proper color tokens will be used (see Badge.config.tsx)
      color={color as MantineBadgeProps["color"]}
      ref={ref}
      size={size}
      variant={variant}
      {...(indicator ? { "data-indicator": true } : {})}
      {...props}
    >
      {indicator ? null : children}
    </MantineBadge>
  );
});
