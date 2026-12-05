import { useSyncExternalStore } from "react";

export const DASHBOARD_MODES = ["build", "style", "preview"] as const;

/**
 * PROTOTYPE: what editing a dashboard is focused on. "build" is about what the cards show,
 * "style" about how they look, and "preview" shows the dashboard without any editing UI.
 */
export type DashboardMode = (typeof DASHBOARD_MODES)[number];

export const isDashboardMode = (value: unknown): value is DashboardMode =>
  DASHBOARD_MODES.some((mode) => mode === value);

// PROTOTYPE: kept outside the app's store, for one dashboard at a time. To ship this, it would
// live with the rest of the dashboard's editing state.
let currentMode: DashboardMode = "build";
const listeners = new Set<() => void>();

function subscribe(listener: () => void) {
  listeners.add(listener);
  return () => {
    listeners.delete(listener);
  };
}

export function setDashboardMode(mode: DashboardMode) {
  if (mode !== currentMode) {
    currentMode = mode;
    listeners.forEach((listener) => listener());
  }
}

export function useDashboardMode() {
  return useSyncExternalStore(subscribe, () => currentMode);
}
