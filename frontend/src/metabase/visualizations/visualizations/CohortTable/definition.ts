import Color from "color";
import { t } from "ttag";

import { color } from "metabase/ui/colors";
import {
  type CompleteSettingDefinitions,
  type VisualizationDefinition,
  columnSettings,
  getDefaultSize,
  getMinSize,
} from "metabase/viz-core";
import type { DatasetColumn, Series } from "metabase-types/api";
import { isOneOf } from "metabase-types/guards";

import {
  COHORT_COLOR_SCALES,
  COHORT_COLUMN_NAMES,
  COHORT_DENSITIES,
  COHORT_VALUE_FORMATS,
  type CohortColumnName,
  type CohortTableSettings,
  type CohortTooltipColumn,
} from "./types";
import { getCohortColumns } from "./utils";

const findMissingColumns = (
  cols: readonly DatasetColumn[],
): CohortColumnName[] =>
  COHORT_COLUMN_NAMES.filter((name) => !cols.some((col) => col.name === name));

const isTooltipColumn = (value: unknown): value is CohortTooltipColumn =>
  typeof value === "object" &&
  value !== null &&
  "name" in value &&
  "title" in value &&
  typeof value.name === "string" &&
  typeof value.title === "string";

const isColor = (value: unknown): value is string => {
  if (typeof value !== "string") {
    return false;
  }
  try {
    Color(value);
    return true;
  } catch {
    return false;
  }
};

export const COHORT_TABLE_SETTINGS: CompleteSettingDefinitions<
  Series,
  CohortTableSettings
> = {
  "cohort.value_format": {
    getSection: () => t`Display`,
    get title() {
      return t`Values`;
    },
    widget: "segmentedControl",
    getDefault: () => "percent",
    isValid: (_series, settings) =>
      isOneOf(COHORT_VALUE_FORMATS, settings["cohort.value_format"]),
    getProps: () => ({
      options: [
        { name: t`Percentages`, value: "percent" },
        { name: t`Counts`, value: "counts" },
      ],
    }),
  },
  "cohort.tooltip_columns": {
    getDefault: () => [],
    isValid: (_series, settings) => {
      const value = settings["cohort.tooltip_columns"];
      return Array.isArray(value) && value.every(isTooltipColumn);
    },
  },
  "cohort.color": {
    getSection: () => t`Display`,
    get title() {
      return t`Base color`;
    },
    widget: "color",
    getDefault: () => color("core-brand"),
    isValid: (_series, settings) => isColor(settings["cohort.color"]),
  },
  "cohort.color_scale": {
    getSection: () => t`Display`,
    get title() {
      return t`Color scale`;
    },
    widget: "segmentedControl",
    getDefault: () => "table",
    isValid: (_series, settings) =>
      isOneOf(COHORT_COLOR_SCALES, settings["cohort.color_scale"]),
    getProps: () => ({
      options: [
        { name: t`Whole table`, value: "table" },
        { name: t`Each column`, value: "column" },
      ],
    }),
  },
  "cohort.show_initial_count": {
    getSection: () => t`Display`,
    get title() {
      return t`Show the initial count`;
    },
    widget: "toggle",
    inline: true,
    getDefault: () => true,
    isValid: (_series, settings) =>
      typeof settings["cohort.show_initial_count"] === "boolean",
  },
  "cohort.density": {
    getSection: () => t`Display`,
    get title() {
      return t`Density`;
    },
    widget: "segmentedControl",
    getDefault: () => "loose",
    isValid: (_series, settings) =>
      isOneOf(COHORT_DENSITIES, settings["cohort.density"]),
    getProps: () => ({
      options: [
        { name: t`Loose`, value: "loose" },
        { name: t`Compact`, value: "compact" },
      ],
    }),
  },
};

export const COHORT_TABLE_DEFINITION: VisualizationDefinition = {
  getUiName: () => t`Cohorts`,
  identifier: "cohort",
  iconName: "table2",
  hidden: true,
  disableVisualizer: true,
  // TODO: the download captures only the visible part of a grid that scrolls
  // inside its card. Turn it on once the full capture built for small
  // multiples (UXW2-96) can be reused here.
  canSavePng: false,
  minSize: getMinSize("table"),
  defaultSize: getDefaultSize("table"),
  checkRenderable: ([
    {
      data: { cols },
    },
  ]) => {
    const missingColumns = findMissingColumns(cols).join(", ");
    if (missingColumns !== "") {
      throw new Error(
        t`The cohort table needs these columns: ${missingColumns}`,
      );
    }
  },
  settings: {
    ...COHORT_TABLE_SETTINGS,
    ...columnSettings({
      getColumns: ([
        {
          data: { cols },
        },
      ]) => Object.values(getCohortColumns(cols) ?? {}),
    }),
  },
};
