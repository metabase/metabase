import type { ColumnTypes, CreateCustomVisualization } from "custom-viz";

import { formatValue as internalFormatValue } from "metabase/value-formatting";
import type { ColumnSettings } from "metabase-types/api";

import { customVizColumnTypes } from "./custom-viz-column-types";

declare global {
  interface Window {
    __METABASE_VIZ_API__?: {
      columnTypes: ColumnTypes;
      formatValue: typeof formatValue;
    };
    __customVizPlugin__?: CreateCustomVisualization<Record<string, unknown>>;
  }
}

function formatValue(value: unknown, options?: ColumnSettings): string {
  const result = internalFormatValue(value, { ...options, jsx: false });
  return String(result ?? "");
}

export function ensureVizApi() {
  window.__METABASE_VIZ_API__ = {
    ...window.__METABASE_VIZ_API__,
    columnTypes: customVizColumnTypes,
    formatValue,
  };
}

export {};
