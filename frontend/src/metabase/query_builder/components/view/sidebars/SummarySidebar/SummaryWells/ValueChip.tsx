import { useIsCurrentQuery } from "metabase/querying/common/hooks/use-is-current-query";
import {
  renameAggregationDependents,
  renameFormula,
} from "metabase/querying/components/FormulaEditor";
import { Ellipsified, FixedSizeIcon } from "metabase/ui";
import type * as Lib from "metabase-lib";
import type { IconName } from "metabase-types/api";

import type { SummaryFormulaInput } from "../SummaryFormulaBar";
import { trackSummaryItemRenamed } from "../analytics";
import type { SummaryQueryChangeOptions, SummaryValueItem } from "../types";
import { isFormulaValue } from "../utils";

import { ColumnValueMenu } from "./ColumnValueMenu";
import { FormulaLabel } from "./FormulaLabel";
import { useWellFieldRef } from "./SummaryWell";
import { WellChip } from "./WellChip";

const VALUE_ICONS: Record<
  Exclude<SummaryValueItem["kind"], "column">,
  IconName
> = {
  count: "sum",
  metric: "metric",
  measure: "ruler",
  expression: "function",
};

type ValueChipProps = {
  query: Lib.Query;
  stageIndex: number;
  item: SummaryValueItem;
  isEditing: boolean;
  /** Absent when the database can't take formulas in this well. */
  formulaInput?: SummaryFormulaInput;
  onChange: (nextQuery: Lib.Query, options?: SummaryQueryChangeOptions) => void;
  onRemove: () => void;
};

export function ValueChip({
  query,
  stageIndex,
  item,
  isEditing,
  formulaInput,
  onChange,
  onRemove,
}: ValueChipProps) {
  const wellFieldRef = useWellFieldRef();
  const isCurrentQuery = useIsCurrentQuery(query, stageIndex);
  const isFormula = isFormulaValue(item);
  const handleRename = async (name: string) => {
    trackSummaryItemRenamed("values");
    const result = await renameFormula(query, stageIndex, item.clause, name);
    if (!isCurrentQuery()) {
      return;
    }
    onChange(result.query, {
      isInPlaceColumnChange: true,
      renamedFormulas: result.renamedExpressions,
    });
  };
  const handleOperatorChange = async (nextQuery: Lib.Query) => {
    const result = await renameAggregationDependents(
      query,
      nextQuery,
      stageIndex,
      item.clause,
    );
    if (!isCurrentQuery()) {
      return;
    }
    onChange(result.query, {
      isInPlaceColumnChange: true,
      renamedFormulas: result.renamedExpressions,
    });
  };
  const handleEditFormula =
    isFormula && formulaInput
      ? () =>
          formulaInput.edit(
            item.clause,
            wellFieldRef?.current ?? null,
            "chip_edit",
          )
      : undefined;
  const label =
    item.kind === "expression" ? (
      <FormulaLabel
        query={query}
        stageIndex={stageIndex}
        clause={item.clause}
        label={item.label}
      />
    ) : (
      <Ellipsified fw="inherit">{item.label}</Ellipsified>
    );

  return (
    <WellChip
      drag={{ kind: "value", item }}
      rename={
        isFormula
          ? {
              name: item.label,
              onStart: () => formulaInput?.closeUnchanged(item.clause) ?? true,
              onRename: handleRename,
            }
          : undefined
      }
      isSelected={isEditing}
      onEditFormula={handleEditFormula}
      onRemove={onRemove}
    >
      {item.kind === "column" ? (
        <>
          {handleEditFormula && label}
          <ColumnValueMenu
            query={query}
            stageIndex={stageIndex}
            item={item}
            hasLabel={!handleEditFormula}
            onChange={handleOperatorChange}
          />
        </>
      ) : (
        <>
          <FixedSizeIcon name={VALUE_ICONS[item.kind]} size={12} />
          {label}
        </>
      )}
    </WellChip>
  );
}
