import type { CardDisplayType, DashboardId } from "metabase-types/api";

export type SkeletonCardContent =
  | { kind: "chart"; display: CardDisplayType | undefined }
  | { kind: "text"; lines: string[]; isHeading: boolean };

export type SkeletonCardPlacement = {
  key: string;
  content: SkeletonCardContent;
  col: number;
  row: number;
  size_x: number;
  size_y: number;
};

export interface CachedSkeletonLayout {
  isFixedWidth?: boolean;
  placements?: SkeletonCardPlacement[];
  tabCount?: number;
  parameterCount?: number;
}

const SKELETON_STORAGE_KEY_PREFIX = "metabase:dashboard-skeleton:";

function isSkeletonCardPlacement(
  value: unknown,
): value is SkeletonCardPlacement {
  if (typeof value !== "object" || value === null) {
    return false;
  }
  return (
    "key" in value &&
    typeof value.key === "string" &&
    "col" in value &&
    typeof value.col === "number" &&
    "row" in value &&
    typeof value.row === "number" &&
    "size_x" in value &&
    typeof value.size_x === "number" &&
    "size_y" in value &&
    typeof value.size_y === "number" &&
    "content" in value &&
    typeof value.content === "object" &&
    value.content !== null
  );
}

export function readCachedSkeletonLayout(
  dashboardId: DashboardId | null,
): CachedSkeletonLayout | null {
  if (dashboardId == null || typeof window === "undefined") {
    return null;
  }
  try {
    const raw = window.sessionStorage.getItem(
      `${SKELETON_STORAGE_KEY_PREFIX}${dashboardId}`,
    );
    if (!raw) {
      return null;
    }
    const parsed: unknown = JSON.parse(raw);
    if (typeof parsed !== "object" || parsed === null) {
      return null;
    }
    const result: CachedSkeletonLayout = {};
    if ("isFixedWidth" in parsed && typeof parsed.isFixedWidth === "boolean") {
      result.isFixedWidth = parsed.isFixedWidth;
    }
    if (
      "placements" in parsed &&
      Array.isArray(parsed.placements) &&
      parsed.placements.every(isSkeletonCardPlacement)
    ) {
      result.placements = parsed.placements;
    }
    if ("tabCount" in parsed && typeof parsed.tabCount === "number") {
      result.tabCount = parsed.tabCount;
    }
    if (
      "parameterCount" in parsed &&
      typeof parsed.parameterCount === "number"
    ) {
      result.parameterCount = parsed.parameterCount;
    }
    return result;
  } catch {
    return null;
  }
}

export function writeCachedSkeletonLayout(
  dashboardId: DashboardId | null,
  patch: CachedSkeletonLayout,
): void {
  if (dashboardId == null || typeof window === "undefined") {
    return;
  }
  try {
    const existing = readCachedSkeletonLayout(dashboardId);
    const merged: CachedSkeletonLayout = { ...existing, ...patch };
    window.sessionStorage.setItem(
      `${SKELETON_STORAGE_KEY_PREFIX}${dashboardId}`,
      JSON.stringify(merged),
    );
  } catch {
    // Ignore storage quota or private-mode errors
  }
}
