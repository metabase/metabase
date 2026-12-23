import { createContext, useContext, useSyncExternalStore } from "react";

/**
 * Which metric definition editor Data Studio shows, picked in the floating
 * prototype bar. Throwaway: lives here so the metric tabs and the prototype
 * pages can both read it.
 */
export const DEFINITION_VARIANTS = [
  { value: "v9", label: "V9", iteration: 9 },
  { value: "v8", label: "V8", iteration: 8 },
  { value: "v8-notebook-picker", label: "Notebook picker", iteration: 8 },
  { value: "v8-beside-chart", label: "Beside chart", iteration: 8 },
  { value: "v7", label: "V7", iteration: 7 },
  { value: "v7-tab-rework", label: "V7 tab rework", iteration: 7 },
  {
    value: "v7-custom-expression",
    label: "CE formula bar",
    iteration: 7,
  },
  {
    value: "v7-custom-expression-2",
    label: "CE popover",
    iteration: 7,
  },
  { value: "popover-c", label: "Popover steps", iteration: 7 },
  { value: "bar-below", label: "Bar below", iteration: 7 },
  { value: "v6", label: "V6", iteration: 6 },
  { value: "v5", label: "V5", iteration: 5 },
  { value: "filters-in-pill", label: "V4", iteration: 4 },
  { value: "extended-mapping", label: "Columns stitching", iteration: 4 },
  { value: "current", label: "Current", iteration: 4 },
] as const;

/** The iterations the floating bar groups its prototypes by. */
export const ITERATIONS = [4, 5, 6, 7, 8, 9] as const;

/** On in the V5 prototype: its tweaks to V4's measure and segment flows. */
export const V5Context = createContext(false);

export const useIsV5 = () => useContext(V5Context);

/** On in the V6 prototype, which builds on V5. */
export const V6Context = createContext(false);

export const useIsV6 = () => useContext(V6Context);

/**
 * On in the V7 prototype, which builds on V6: measures and segments are
 * typed in the bar and named in a popover, with no modals.
 */
export const V7Context = createContext(false);

export const useIsV7 = () => useContext(V7Context);

const POPOVER_STYLES = {
  v7: "pill-expression",
  v8: "sidebar",
  "v8-notebook-picker": "sidebar",
  "v8-beside-chart": "sidebar",
  v9: "sidebar",
  "v7-one-page": "pill-expression",
  "v7-tabs": "pill-expression",
  "v7-step-title": "pill-expression",
  "v7-bottom-bar": "pill-expression",
  "popover-c": "drill",
  "bar-below": "formula",
  "v7-custom-expression": "inline-expression",
  "v7-custom-expression-2": "expression-popover",
} as const;

export type MeasureCreateStyle =
  | "inline"
  | (typeof POPOVER_STYLES)[keyof typeof POPOVER_STYLES];

const isPopoverVariant = (
  variant: string,
): variant is keyof typeof POPOVER_STYLES => variant in POPOVER_STYLES;

/** How a variant makes a New measure: V7's draft in the bar, or a popover. */
export const measureCreateStyleOf = (variant: string): MeasureCreateStyle =>
  isPopoverVariant(variant) ? POPOVER_STYLES[variant] : "inline";

/**
 * Popover steps: how New measure is made; `inline` is V7's draft in the bar.
 * Bar below (`formula`): New measure opens a formula bar under the bar.
 * V7 custom expression (`inline-expression`): V7, plus `=` typed first in the
 * bar opens the formula bar under it.
 */
export const MeasureCreateStyleContext =
  createContext<MeasureCreateStyle>("inline");

export const useMeasureCreateStyle = () =>
  useContext(MeasureCreateStyleContext);

/** V7, V7 tab rework and V8: Definition first, no About tab. */
export const isTabReworkVariant = (variant: string) =>
  variant === "v7" || variant === "v7-tab-rework" || isV8Variant(variant);

/** V8: V7, plus Overview back, and New measure / segment in a side panel. */
export const isV8Variant = (variant: string) =>
  variant === "v8" || isNotebookPickerVariant(variant);

/** V8 notebook picker, and the variants that build on it. */
export const isNotebookPickerVariant = (variant: string) =>
  variant === "v8-notebook-picker" || isBesideChartVariant(variant);

/** V8 beside chart: V8 notebook picker, but its side panels open beside the chart. */
export const isBesideChartVariant = (variant: string) =>
  variant === "v8-beside-chart" || isV9Variant(variant);

/**
 * V9, as an admin or not: V8 beside chart, with the definition and the chart in
 * two cards as tall as the screen, and larger text in the expression bar.
 */
export const isV9Variant = (variant: string) =>
  variant === "v9" || variant === "v9-non-admin";

export const V9Context = createContext(false);

export const useIsV9 = () => useContext(V9Context);

/** V8 notebook picker: New measure's table is picked as in a question's Data step. */
export const NotebookPickerContext = createContext(false);

export const useHasNotebookPicker = () => useContext(NotebookPickerContext);

/** V8 beside chart: every side panel takes About's place, right of the chart. */
export const PanelBesideChartContext = createContext(false);

export const useIsPanelBesideChart = () => useContext(PanelBesideChartContext);

/** The variants that build on V5, V6 and V7. */
export const isV7OrLater = (variant: string) =>
  isTabReworkVariant(variant) || isPopoverVariant(variant);
export const isV6OrLater = (variant: string) =>
  variant === "v6" || isV7OrLater(variant);
export const isV5OrLater = (variant: string) =>
  variant === "v5" || isV6OrLater(variant);

export type DefinitionVariant = (typeof DEFINITION_VARIANTS)[number]["value"];

const STORAGE_KEY = "metabase.prototypes.metric-definition-variant-v9";
const DEFAULT_VARIANT: DefinitionVariant = "v9";

const listeners = new Set<() => void>();

function readVariant(): DefinitionVariant {
  const stored = window.localStorage.getItem(STORAGE_KEY);
  return (
    DEFINITION_VARIANTS.find(({ value }) => value === stored)?.value ??
    DEFAULT_VARIANT
  );
}

const notify = () => listeners.forEach((listener) => listener());

const subscribe = (listener: () => void) => {
  listeners.add(listener);
  return () => {
    listeners.delete(listener);
  };
};

export function setDefinitionVariant(variant: DefinitionVariant) {
  window.localStorage.setItem(STORAGE_KEY, variant);
  notify();
}

export function useDefinitionVariant(): DefinitionVariant {
  return useSyncExternalStore(subscribe, readVariant);
}

/**
 * The New metric page's own choice. The `v7…` values are V8 now; `v7` is
 * the one with the stepper. V9 has Definition and Dimensions as a switch above the card.
 */
export const NEW_METRIC_VARIANTS = [
  { value: "v9", label: "V9", iteration: 9 },
  { value: "v7", label: "V8", iteration: 8 },
  { value: "v7-step-title", label: "V8 step title", iteration: 8 },
  { value: "v7-bottom-bar", label: "V8 bottom bar", iteration: 8 },
  { value: "v7-one-page", label: "V8 one page", iteration: 8 },
  { value: "v7-tabs", label: "V8 tabs", iteration: 8 },
  { value: "v6", label: "V6", iteration: 6 },
  { value: "v5", label: "V5", iteration: 5 },
  { value: "filters-in-pill", label: "V4", iteration: 4 },
  { value: "current", label: "Current", iteration: 4 },
] as const;

export type NewMetricVariant = (typeof NEW_METRIC_VARIANTS)[number]["value"];

/** New metric's V8 and V9: New measure / segment open in V8 notebook picker's side panel. */
export const isV8OrLaterNewMetricVariant = (variant: NewMetricVariant) =>
  NEW_METRIC_VARIANTS.some(
    ({ value, iteration }) => value === variant && iteration >= 8,
  );

// A new default gets a new key, so it also shows to whoever picked a variant before.
const NEW_METRIC_STORAGE_KEY = "metabase.prototypes.new-metric-variant-v9";
const DEFAULT_NEW_METRIC_VARIANT: NewMetricVariant = "v9";

function readNewMetricVariant(): NewMetricVariant {
  const stored = window.localStorage.getItem(NEW_METRIC_STORAGE_KEY);
  return (
    NEW_METRIC_VARIANTS.find(({ value }) => value === stored)?.value ??
    DEFAULT_NEW_METRIC_VARIANT
  );
}

export function setNewMetricVariant(variant: NewMetricVariant) {
  window.localStorage.setItem(NEW_METRIC_STORAGE_KEY, variant);
  notify();
}

export function useNewMetricVariant(): NewMetricVariant {
  return useSyncExternalStore(subscribe, readNewMetricVariant);
}

/**
 * Dimensions-tab-only prototypes, picked next to the definition ones in the
 * Dimensions tab's bar. "none" shows whatever the definition variant shows.
 */
export const DIMENSION_VARIANTS = [
  { value: "v3-side-by-side", label: "V3 side by side", iteration: 4 },
  { value: "v4-side-by-side", label: "V4 side by side", iteration: 4 },
  { value: "v4-alien-spaceship", label: "V4 alien spaceship", iteration: 4 },
] as const;

export type DimensionVariant =
  | (typeof DIMENSION_VARIANTS)[number]["value"]
  | "none";

const DIMENSION_STORAGE_KEY = "metabase.prototypes.metric-dimension-variant";

function readDimensionVariant(): DimensionVariant {
  const stored = window.localStorage.getItem(DIMENSION_STORAGE_KEY);
  return (
    DIMENSION_VARIANTS.find(({ value }) => value === stored)?.value ?? "none"
  );
}

export function setDimensionVariant(variant: DimensionVariant) {
  window.localStorage.setItem(DIMENSION_STORAGE_KEY, variant);
  notify();
}

export function useDimensionVariant(): DimensionVariant {
  return useSyncExternalStore(subscribe, readDimensionVariant);
}

/** On where the V6 prototype is shown to a non-admin: nothing is editable. */
export const ReadOnlyContext = createContext(false);

export const useIsReadOnly = () => useContext(ReadOnlyContext);

/**
 * The main app's metric pages: as they are, or an iteration for a non-admin.
 * `label` names the variant within its `group` (the iteration).
 */
export const MAIN_APP_VARIANTS = [
  { value: "current", label: "Current", group: "Current" },
  { value: "v6-non-admin", label: "V6", group: "Iteration 6 as non-admin" },
  { value: "v7-non-admin", label: "V7", group: "Iteration 7 as non-admin" },
  { value: "v8-non-admin", label: "V8", group: "Iteration 8 as non-admin" },
  {
    value: "v8-revised-about",
    label: "Revised about",
    group: "Iteration 8 as non-admin",
  },
  {
    value: "v8-sections",
    label: "One pager",
    group: "Iteration 8 as non-admin",
  },
  {
    value: "v8-no-sidebar",
    label: "One pager with menu",
    group: "Iteration 8 as non-admin",
    isOther: true,
  },
  { value: "v9-non-admin", label: "V9", group: "Iteration 9 as non-admin" },
] as const;

/** V8 as a non-admin, in any variant, and V9, which builds on it. */
export const isV8NonAdminVariant = (variant: string) =>
  variant === "v9-non-admin" ||
  variant === "v8-non-admin" ||
  variant === "v8-revised-about" ||
  isV8OnePagerVariant(variant);

/** V8's one-page variants: no tabs, no bar, no About panel. */
export const isV8OnePagerVariant = (variant: string) =>
  variant === "v8-no-sidebar" || variant === "v8-sections";

/**
 * V8 no sidebar: one page. The Overview card has no bar and no About panel;
 * the description and definition sit in cards under the chart.
 */
export const V8NoSidebarContext = createContext(false);

export const useIsV8NoSidebar = () => useContext(V8NoSidebarContext);

/**
 * V8 sections (one pager): Definition, Overview and Relationships sections,
 * no menu. The sidebar's cards go above the chart, not under it.
 */
export const V8SectionsContext = createContext(false);

export const useIsV8Sections = () => useContext(V8SectionsContext);

/**
 * Iteration 8 as a non-admin: the Definition keeps the read-only bar and the
 * chart, where V7's Overview had only the number.
 */
export const V8NonAdminContext = createContext<number | null>(null);

/** The metric's card id in Iteration 8 as a non-admin, for its Explore button. */
export const useV8NonAdminCardId = () => useContext(V8NonAdminContext);

export type MainAppVariant = (typeof MAIN_APP_VARIANTS)[number]["value"];

const MAIN_APP_STORAGE_KEY = "metabase.prototypes.main-app-metric-variant-v9";

function readMainAppVariant(): MainAppVariant {
  const stored = window.localStorage.getItem(MAIN_APP_STORAGE_KEY);
  return (
    MAIN_APP_VARIANTS.find(({ value }) => value === stored)?.value ??
    "v9-non-admin"
  );
}

export function setMainAppVariant(variant: MainAppVariant) {
  window.localStorage.setItem(MAIN_APP_STORAGE_KEY, variant);
  notify();
}

export function useMainAppVariant(): MainAppVariant {
  return useSyncExternalStore(subscribe, readMainAppVariant);
}
