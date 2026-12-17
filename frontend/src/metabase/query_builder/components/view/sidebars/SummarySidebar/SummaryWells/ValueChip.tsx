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
import { FormulaEditButton } from "./FormulaEditButton";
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
    const result = await renameFormula(query, stageIndex, item.clause, name);
    if (!isCurrentQuery()) {
      return;
    }
    trackSummaryItemRenamed("values");
    onChange(result.query, {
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
      renamedFormulas: result.renamedExpressions,
    });
  };
  const handleEdit =
    isFormula && formulaInput
      ? () =>
          formulaInput.edit(
            item.clause,
            wellFieldRef?.current ?? null,
            "chip_edit",
          )
      : undefined;
  const icon =
    item.kind === "column" ? null : (
      <FixedSizeIcon name={VALUE_ICONS[item.kind]} size={12} />
    );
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
        isFormula && !isEditing
          ? { name: item.label, onRename: handleRename }
          : undefined
      }
      isSelected={isEditing}
      onRemove={onRemove}
    >
      {handleEdit && (
        <FormulaEditButton
          label={item.label}
          isEditing={isEditing}
          onEdit={handleEdit}
          onCancelEdit={() => formulaInput?.cancelEdit(item.clause)}
        >
          {icon}
          {label}
        </FormulaEditButton>
      )}
      {item.kind === "column" && (
        <ColumnValueMenu
          query={query}
          stageIndex={stageIndex}
          item={item}
          hasLabel={!handleEdit}
          onChange={handleOperatorChange}
        />
      )}
      {item.kind !== "column" && !handleEdit && (
        <>
          {icon}
          {label}
        </>
      )}
    </WellChip>
  );
}
