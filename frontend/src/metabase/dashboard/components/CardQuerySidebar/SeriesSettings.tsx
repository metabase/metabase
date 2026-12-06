import { useState } from "react";
import { t } from "ttag";

import { Box, SegmentedControl } from "metabase/ui";

import { OptionList } from "./OptionList";
import {
  type BuiltSeries,
  type CardDraft,
  canUseOperator,
  getColumnName,
  getColumnValue,
  getCountValue,
  getOperatorChoices,
  getOperatorColumns,
  getOperatorShortName,
  setSeriesValue,
  withOperator,
} from "./card-draft";
import { getItemKey } from "./summary/utils";

type SettingsTab = "summarization" | "column";

/**
 * PROTOTYPE: what a series built here measures, in two steps: how it's summarized ("Sum of") and
 * the column that is summarized. Picking a summarization the current column can't use, or one
 * after "Count of rows", moves on to the columns.
 */
export function SeriesSettings({
  series,
  draft,
  onChange,
  onClose,
}: {
  series: BuiltSeries;
  draft: CardDraft;
  onChange: (draft: CardDraft) => void;
  onClose: () => void;
}) {
  const { base, value } = series;
  const [tab, setTab] = useState<SettingsTab>("summarization");
  // a summarization picked while it still needs a column
  const [pendingOperator, setPendingOperator] = useState<string | null>(null);
  const currentOperator = getOperatorShortName(value);
  const columnOperator =
    pendingOperator ?? (value?.type === "column" ? currentOperator : null);
  const columns = getOperatorColumns(base, columnOperator);

  const handleChange = (nextValue: BuiltSeries["value"]) => {
    if (nextValue != null) {
      onChange(setSeriesValue(draft, series.id, nextValue));
    }
    onClose();
  };

  const handlePickOperator = (shortName: string) => {
    if (shortName === "count") {
      handleChange(getCountValue());
    } else if (value != null && canUseOperator(base, value, shortName)) {
      handleChange(withOperator(value, shortName));
    } else {
      setPendingOperator(shortName);
      setTab("column");
    }
  };

  const handlePickColumn = (columnKey: string) => {
    const column = columns.find(
      (column) => getItemKey(base, column) === columnKey,
    );
    if (column != null) {
      handleChange(getColumnValue(base, column, columnOperator));
    }
  };

  return (
    <Box>
      <SegmentedControl
        fullWidth
        mb="sm"
        aria-label={t`Series settings`}
        value={tab}
        data={[
          { value: "summarization", label: t`Summarization` },
          { value: "column", label: t`Column` },
        ]}
        onChange={setTab}
      />
      {tab === "summarization" ? (
        <OptionList
          options={getOperatorChoices(base).map((choice) => ({
            key: choice.shortName,
            label: choice.label,
          }))}
          selectedKey={pendingOperator ?? currentOperator}
          onPick={handlePickOperator}
        />
      ) : (
        <OptionList
          options={columns.map((column) => ({
            key: getItemKey(base, column),
            label: getColumnName(base, column),
          }))}
          selectedKey={
            value?.type === "column" ? getItemKey(base, value.column) : null
          }
          emptyText={t`No column can be summarized this way`}
          onPick={handlePickColumn}
        />
      )}
    </Box>
  );
}
