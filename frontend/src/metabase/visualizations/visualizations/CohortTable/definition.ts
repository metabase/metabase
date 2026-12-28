import Color from "color";
import { t } from "ttag";

import { color } from "metabase/ui/colors";
import {
  type SeriesSettingDefinition,
  type VisualizationDefinition,
  columnSettings,
  getDefaultSize,
  getMinSize,
} from "metabase/viz-core";
import { type DatasetColumn, dateTimeUnits } from "metabase-types/api";
import { isOneOf } from "metabase-types/guards";

import {
  COHORT_COLOR_SCALES,
  COHORT_COLUMN_NAMES,
  COHORT_DENSITIES,
  COHORT_VALUE_FORMATS,
  type CohortTableSettings,
} from "./types";

const FORMATTED_COLUMN_NAMES: readonly string[] = [
  COHORT_COLUMN_NAMES.cohort,
  COHORT_COLUMN_NAMES.cohort_size,
  COHORT_COLUMN_NAMES.retained,
];

const findMissingColumns = (cols: readonly DatasetColumn[]) =>
  Object.values(COHORT_COLUMN_NAMES).filter(
    (name) => !cols.some((col) => col.name === name),
  );

const isStringArray = (value: unknown): value is string[] =>
  Array.isArray(value) && value.every((item) => typeof item === "string");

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

/**
 * Every setting has to check its stored value and have a default, so that the
 * computed `CohortTableSettings` always has all of them.
 */
type CohortTableSettingDefinitions = Record<
  keyof CohortTableSettings,
  SeriesSettingDefinition &
    Required<Pick<SeriesSettingDefinition, "getDefault" | "isValid">>
>;

const COHORT_TABLE_SETTINGS: CohortTableSettingDefinitions = {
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
    isValid: (_series, settings) =>
      isStringArray(settings["cohort.tooltip_columns"]),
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
  "cohort.period_unit": {
    getDefault: () => null,
    isValid: (_series, settings) => {
      const unit: unknown = settings["cohort.period_unit"];
      return unit === null || isOneOf(dateTimeUnits, unit);
    },
  },
};

export const COHORT_TABLE_DEFINITION: VisualizationDefinition = {
  getUiName: () => t`Cohorts`,
  identifier: "cohort",
  iconName: "table2",
  hidden: true,
  disableVisualizer: true,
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
      getColumns: (
        [
          {
            data: { cols },
          },
        ],
        settings,
      ) => {
        const tooltipColumns: unknown = settings["cohort.tooltip_columns"];
        return cols.filter(
          (col) =>
            FORMATTED_COLUMN_NAMES.includes(col.name) ||
            (isStringArray(tooltipColumns) &&
              tooltipColumns.includes(col.name)),
        );
      },
      readDependencies: ["cohort.tooltip_columns"],
    }),
  },
};
