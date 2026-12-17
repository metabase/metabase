import Color from "color";

import { getColors, staticVizOverrides } from "metabase/lib/colors/colors";
import { color } from "metabase/lib/colors/palette";
import type { ColorPalette } from "metabase/lib/colors/types";
import { isNotNull } from "metabase/lib/types";
import type { ColorGetter } from "metabase/visualizations/types";
import type { VisualizationSettings } from "metabase-types/api";
import { isObject } from "metabase-types/guards";

export const createColorGetter = (
  instanceColors: ColorPalette = {},
): ColorGetter => {
  const palette = { ...getColors(instanceColors), ...staticVizOverrides };

  return (colorName: string) => {
    const value = color(colorName, palette);

    // Ensure that hex values are given for static viz
    return Color(value).hex();
  };
};

const COLOR_SETTING_KEY = /colou?rs?$/i;

const SANKEY_EDGE_COLOR_SETTING = "sankey.edge_color";
const SANKEY_EDGE_COLOR_MODES: readonly string[] = ["source", "target", "gray"];

const DROP = Symbol("drop");

const normalizeColor = (value: string): string | undefined => {
  try {
    const parsed = Color(value);
    return parsed.alpha() === 1 ? parsed.hex() : parsed.rgb().string();
  } catch {
    return undefined;
  }
};

const normalizeColorList = (values: unknown[]): string[] | typeof DROP => {
  const colors = values.map((value) =>
    typeof value === "string" ? normalizeColor(value) : undefined,
  );
  return colors.every(isNotNull) ? colors : DROP;
};

const normalizeColorValue = (value: unknown): unknown => {
  if (typeof value === "string") {
    return normalizeColor(value) ?? DROP;
  }
  if (Array.isArray(value)) {
    return normalizeColorList(value);
  }
  return normalizeNestedColors(value);
};

const normalizeEntries = (
  object: Record<string, unknown>,
  normalize: (value: unknown, key: string) => unknown,
): Record<string, unknown> =>
  Object.fromEntries(
    Object.entries(object).flatMap(([key, value]) => {
      const normalized = normalize(value, key);
      return normalized === DROP ? [] : [[key, normalized]];
    }),
  );

const normalizeNestedColors = (value: unknown): unknown => {
  if (Array.isArray(value)) {
    return value.map(normalizeNestedColors);
  }
  if (isObject(value)) {
    return normalizeEntries(value, (entry, key) =>
      COLOR_SETTING_KEY.test(key)
        ? normalizeColorValue(entry)
        : normalizeNestedColors(entry),
    );
  }
  return value;
};

const normalizeTopLevelSetting = (key: string, value: unknown): unknown => {
  if (key === SANKEY_EDGE_COLOR_SETTING) {
    const isMode =
      typeof value === "string" && SANKEY_EDGE_COLOR_MODES.includes(value);
    return isMode ? value : DROP;
  }
  if (!COLOR_SETTING_KEY.test(key)) {
    return normalizeNestedColors(value);
  }
  // Only top-level colour maps (`pie.colors`) are keyed by data; nested keys are series or column names.
  const isColorMap = isObject(value) && !Array.isArray(value);
  return isColorMap
    ? normalizeEntries(value, (entry) =>
        typeof entry === "string" ? (normalizeColor(entry) ?? DROP) : entry,
      )
    : normalizeColorValue(value);
};

/** Rewrites colours as hex or `rgba()` and drops unparseable ones, so the SVG renderer only gets well-formed colours. */
export const normalizeSettingsColors = (
  settings: Record<string, unknown>,
): Record<string, unknown> =>
  normalizeEntries(settings, (value, key) =>
    normalizeTopLevelSetting(key, value),
  );

export const normalizeVisualizationColors = (
  settings: VisualizationSettings,
): VisualizationSettings =>
  // Only swaps colour strings or drops colour keys, which renderers read as unset.
  normalizeSettingsColors(settings) as VisualizationSettings;

export type WaterfallColors = {
  waterfallTotal: string;
  waterfallPositive: string;
  waterfallNegative: string;
};
