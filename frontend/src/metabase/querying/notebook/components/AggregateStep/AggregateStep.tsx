import { useMemo } from "react";
import { t } from "ttag";

import { useLocale } from "metabase/common/hooks";
import { useTranslateContent } from "metabase/content-translation/hooks";
import { PLUGIN_CONTENT_TRANSLATION } from "metabase/content-translation/plugins";
import { AggregationPicker } from "metabase/querying/common/components/AggregationPicker";
import { useIsCurrentQuery } from "metabase/querying/common/hooks/use-is-current-query";
import * as Lib from "metabase-lib";

import type { NotebookQueryUpdate, NotebookStepProps } from "../../types";
import { ClauseStep } from "../ClauseStep";

export function AggregateStep({
  query,
  step,
  color,
  isLastOpened,
  readOnly,
  updateQuery,
}: NotebookStepProps) {
  const { question, stageIndex } = step;
  const isCurrentQuery = useIsCurrentQuery(query, stageIndex);
  const isMetric = question.type() === "metric";
  const tc = useTranslateContent();
  const { locale } = useLocale();

  const aggregations = useMemo(() => {
    return Lib.aggregations(query, stageIndex);
  }, [query, stageIndex]);

  const hasAddButton = !readOnly && (!isMetric || aggregations.length === 0);
  const hasRemoveButton = !readOnly && !isMetric;

  const handleReorderAggregation = (
    sourceClause: Lib.AggregationClause,
    targetClause: Lib.AggregationClause,
  ) => {
    const nextQuery = Lib.swapClauses(
      query,
      stageIndex,
      sourceClause,
      targetClause,
    );
    updateQuery(nextQuery);
  };

  const handleRemoveAggregation = (clause: Lib.AggregationClause) => {
    const nextQuery = Lib.removeClause(query, stageIndex, clause);
    updateQuery(nextQuery);
  };

  const renderAggregationName = (aggregation: Lib.AggregationClause) =>
    PLUGIN_CONTENT_TRANSLATION.translateColumnDisplayName({
      displayName: Lib.displayInfo(query, stageIndex, aggregation)
        .longDisplayName,
      tc,
      locale,
    });

  return (
    <ClauseStep
      items={aggregations}
      initialAddText={t`Pick a function or metric`}
      readOnly={readOnly}
      color={color}
      isLastOpened={isLastOpened}
      hasAddButton={hasAddButton}
      hasRemoveButton={hasRemoveButton}
      renderName={renderAggregationName}
      renderPopover={({ item: aggregation, index, onClose }) => (
        <AggregationPopover
          query={query}
          stageIndex={stageIndex}
          clause={aggregation}
          clauseIndex={index}
          onQueryChange={updateQuery}
          isCurrentQuery={isCurrentQuery}
          onClose={onClose}
          readOnly={readOnly}
        />
      )}
      onReorder={handleReorderAggregation}
      onRemove={handleRemoveAggregation}
      data-testid="aggregate-step"
    />
  );
}

interface AggregationPopoverProps {
  query: Lib.Query;
  stageIndex: number;
  clause?: Lib.AggregationClause;
  clauseIndex?: number;
  onQueryChange: NotebookQueryUpdate;
  isCurrentQuery: () => boolean;
  onClose: () => void;
  readOnly?: boolean;
}

function AggregationPopover({
  query,
  stageIndex,
  clause,
  clauseIndex,
  onQueryChange,
  isCurrentQuery,
  onClose,
  readOnly,
}: AggregationPopoverProps) {
  const isUpdate = clause != null && clauseIndex != null;

  const operators = useMemo(() => {
    const baseOperators = Lib.availableAggregationOperators(query, stageIndex);
    return isUpdate
      ? Lib.selectedAggregationOperators(baseOperators, clause)
      : baseOperators;
  }, [query, clause, stageIndex, isUpdate]);

  const handleQueryChange = async (nextQuery: Lib.Query) => {
    const nextClause =
      clauseIndex != null
        ? Lib.aggregations(nextQuery, stageIndex).at(clauseIndex)
        : undefined;
    const isInPlaceColumnChange =
      clause != null && clauseIndex != null && nextClause != null;
    const isRenamed =
      isInPlaceColumnChange &&
      Lib.displayInfo(nextQuery, stageIndex, nextClause).displayName !==
        Lib.displayInfo(query, stageIndex, clause).displayName;
    if (!isRenamed) {
      onQueryChange(nextQuery, { isInPlaceColumnChange });
      return;
    }
    // the formulas of later stages that refer to the renamed aggregation can have their names include renamed aggregation
    // and thus should be updated as well
    const renamedQuery =
      await import("metabase/querying/components/FormulaEditor")
        .then(({ renameDependentFormulas }) =>
          renameDependentFormulas(query, nextQuery, stageIndex, {
            type: "aggregation",
            index: clauseIndex,
          }),
        )
        .then((result) => result.query)
        .catch((error) => {
          console.error(error);
          return nextQuery;
        });
    if (!isCurrentQuery()) {
      return;
    }
    onQueryChange(renamedQuery, { isInPlaceColumnChange: true });
  };

  return (
    <AggregationPicker
      query={query}
      stageIndex={stageIndex}
      clause={clause}
      clauseIndex={clauseIndex}
      operators={operators}
      allowCustomExpressions
      onQueryChange={handleQueryChange}
      onClose={onClose}
      readOnly={readOnly}
    />
  );
}
