import { useSyncExternalStore } from "react";

/**
 * Which metric definition editor Data Studio shows, picked in the floating
 * prototype bar. Throwaway: lives here so the metric tabs and the prototype
 * pages can both read it.
 */
export const DEFINITION_VARIANTS = [
  { value: "extended-mapping", label: "Extended mapping" },
  { value: "filters-in-pill", label: "V3" },
  { value: "current", label: "Current" },
] as const;

export type DefinitionVariant = (typeof DEFINITION_VARIANTS)[number]["value"];

const STORAGE_KEY = "metabase.prototypes.metric-definition-variant";
const DEFAULT_VARIANT: DefinitionVariant = "extended-mapping";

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
