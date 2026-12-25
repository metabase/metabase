import type { ValuePickerProps } from "metabase/filter-bar";
import type * as Lib from "metabase-lib";

import { HistogramSlider } from "./HistogramSlider";
import { useHistogram } from "./use-histogram";
import {
  getChangedValues,
  getSliderValues,
  isBinSelected,
  toNumber,
} from "./utils";

type NumberValuePickerProps = ValuePickerProps<Lib.FilterClause> & {
  column: Lib.ColumnMetadata;
  baseQuery: Lib.Query;
  stageIndex: number;
};

export const NumberValuePicker = ({
  parts,
  column,
  baseQuery,
  stageIndex,
  onChange,
  onApply,
}: NumberValuePickerProps) => {
  const histogram = useHistogram({ query: baseQuery, stageIndex, column });
  if (!histogram) {
    return null;
  }

  const { operator } = parts.operator;
  const values = parts.values.map(toNumber);

  return (
    <HistogramSlider
      histogram={histogram}
      values={getSliderValues(operator, values, histogram)}
      isBinSelected={(bin) => isBinSelected(operator, values, bin)}
      onChange={(newValues, thumbIndex) =>
        onChange({
          values: getChangedValues(operator, parts.values, newValues),
          inputIndex: thumbIndex,
          shouldCommit: false,
        })
      }
      onChangeEnd={onApply}
    />
  );
};
