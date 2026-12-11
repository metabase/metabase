import cx from "classnames";
import _ from "underscore";

import CS from "metabase/css/core/index.css";
import { Flex, Icon, useMantineTheme } from "metabase/ui";
import { adjustBrightness, color } from "metabase/ui/colors";
import { COLLAPSED_ROWS_SETTING } from "metabase/visualizations/lib/data_grid";
import type {
  PivotTableCollapsedRowsSetting,
  RowValue,
  VisualizationSettings,
} from "metabase-types/api";

import S from "./PivotTable.module.css";

interface RowToggleIconProps {
  value: number | string[];
  settings: VisualizationSettings;
  updateSettings: (settings: VisualizationSettings) => void;
  hideUnlessCollapsed?: boolean;
  getRowPathsForDepth?: (depth: number) => RowValue[][];
  "data-testid"?: string;
}

export function RowToggleIcon({
  value,
  settings,
  updateSettings,
  hideUnlessCollapsed,
  getRowPathsForDepth = () => [],
  "data-testid": testId,
}: RowToggleIconProps) {
  const theme = useMantineTheme();

  if (value == null) {
    return null;
  }
  // Unjustified type cast. FIXME
  const setting = settings[
    COLLAPSED_ROWS_SETTING
  ] as PivotTableCollapsedRowsSetting;
  const ref = JSON.stringify(value);
  const isColumn = !Array.isArray(value);
  const columnRef = isColumn ? null : JSON.stringify(value.length);
  const settingValue: PivotTableCollapsedRowsSetting["value"] =
    setting.value || [];
  const isColumnCollapsed =
    // Unjustified type cast. FIXME
    !isColumn && settingValue.includes(columnRef as string);
  const isCollapsed = settingValue.includes(ref) || isColumnCollapsed;

  if (hideUnlessCollapsed && !isCollapsed) {
    // subtotal rows shouldn't have an icon unless the section is collapsed
    return null;
  }

  // The giant nested ternary below picks the right function to toggle the current button.
  // That depends on whether we're a row or column header and whether we're open or closed.
  const toggle =
    isColumn && !isCollapsed // click on open column
      ? (settingValue: PivotTableCollapsedRowsSetting["value"]) =>
          settingValue
            .filter((v) => {
              const parsed: unknown = JSON.parse(v);
              return !(Array.isArray(parsed) && parsed.length === value);
            }) // remove any already collapsed items in this column
            .concat(ref) // add column to list
      : !isColumn && isColumnCollapsed // single row in collapsed column
        ? (settingValue: PivotTableCollapsedRowsSetting["value"]) => {
            const remaining = settingValue.filter((v) => v !== columnRef);
            const existing = new Set(remaining);
            const otherPaths = getRowPathsForDepth(value.length)
              .filter((item) => !_.isEqual(item, value))
              .map((item) => JSON.stringify(item))
              .filter((serialized) => !existing.has(serialized));
            return remaining.concat(otherPaths);
          }
        : isCollapsed // closed row or column
          ? (settingValue: PivotTableCollapsedRowsSetting["value"]) =>
              settingValue.filter((v) => v !== ref)
          : // open row or column
            (settingValue: PivotTableCollapsedRowsSetting["value"]) =>
              settingValue.concat(ref);

  const { textColor, backgroundColor } = theme.other.pivotTable.rowToggle;
  const hoverColor = adjustBrightness(backgroundColor, 0.2, 0.2);

  return (
    <Flex
      className={cx(S.rowToggle, CS.cursorPointer)}
      align="center"
      p="xxs"
      style={{
        "--pivot-row-toggle-color": color(textColor),
        "--pivot-row-toggle-bg": color(backgroundColor),
        "--pivot-row-toggle-hover-bg": hoverColor,
      }}
      data-testid={testId}
      onClick={(e) => {
        e.stopPropagation();
        updateSettings({
          [COLLAPSED_ROWS_SETTING]: {
            ...setting,
            value: toggle(settingValue),
          },
        });
      }}
    >
      <Icon name={isCollapsed ? "add" : "dash"} size={8} />
    </Flex>
  );
}
