export const BADGE_SIZES = ["xs", "sm", "md", "lg"] as const;

export type BadgeSize = (typeof BADGE_SIZES)[number];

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
