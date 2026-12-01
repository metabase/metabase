/* eslint-disable @typescript-eslint/no-unsafe-assignment -- FIXME: any-typed values */
import _ from "underscore";

import type { VisualizerVizDefinitionWithColumns } from "metabase/redux/store/visualizer";
import { getColumnKey } from "metabase-lib/v1/queries/utils/column-key";

export function removeColumnsFromState(
  state: VisualizerVizDefinitionWithColumns,
  columnNames: string[],
) {
  state.columns = state.columns.filter(
    (col) => !columnNames.includes(col.name),
  );
  state.columnValuesMapping = _.omit(state.columnValuesMapping, columnNames);

  const { series_settings, column_settings } = state.settings;
  if (series_settings) {
    state.settings.series_settings = _.omit(series_settings, columnNames);
  }
  if (column_settings) {
    state.settings.column_settings = _.omit(
      column_settings,
      columnNames.map((name) => getColumnKey({ name })),
    );
  }
}

/**
 * Ensures that the column is removed from the state if it is not used in any settings.
 *
 * @param state the state (will be mutated)
 * @param columnName the name of the column to remove
 * @param settingsKeys the settings keys to check against
 */
export function removeColumnFromStateUnlessUsedElseWhere(
  state: VisualizerVizDefinitionWithColumns,
  columnName: string,
  settingsKeys: string[],
) {
  const columnUsedInSettings = settingsKeys.some((key) => {
    const setting = state.settings[key];
    if (Array.isArray(setting)) {
      return setting.some((item) => item === columnName);
    }

    return state.settings[key] === columnName;
  });

  if (columnUsedInSettings) {
    return;
  }

  removeColumnsFromState(state, [columnName]);
}
