import { type JSX, useMemo } from "react";

import { useTranslateContent } from "metabase/content-translation/hooks";
import { useIsCurrentQuery } from "metabase/querying/common/hooks/use-is-current-query";
import * as Lib from "metabase-lib";
import { getUniqueExpressionName } from "metabase-lib/v1/queries/utils/expression";

import {
  ExpressionWidget,
  useExpressionWidgetChunk,
} from "../../../components/expressions/ExpressionWidget";
import type { NotebookQueryUpdate, NotebookStepProps } from "../../types";
import { ClauseStep } from "../ClauseStep";

export const ExpressionStep = ({
  color,
  updateQuery,
  isLastOpened,
  reportTimezone,
  readOnly,
  step,
}: NotebookStepProps): JSX.Element => {
  const { query, stageIndex } = step;
  const isCurrentQuery = useIsCurrentQuery(query, stageIndex);
  const tc = useTranslateContent();

  // A new custom column opens its popover as soon as the step appears. The
  // widget is a separate chunk, so hold the popover shut until it arrives:
  // `renderPopover` returning null disables it.
  const isWidgetLoaded = useExpressionWidgetChunk();

  const expressions = useMemo(
    () => Lib.expressions(query, stageIndex),
    [query, stageIndex],
  );

  const renderExpressionName = (expression: Lib.ExpressionClause) => {
    return tc(Lib.displayInfo(query, stageIndex, expression).longDisplayName);
  };

  const handleReorderExpression = (
    sourceClause: Lib.ExpressionClause,
    targetClause: Lib.ExpressionClause,
  ) => {
    const nextQuery = Lib.swapClauses(
      query,
      stageIndex,
      sourceClause,
      targetClause,
    );
    updateQuery(nextQuery);
  };

  const handleRemoveExpression = (clause: Lib.ExpressionClause) => {
    const nextQuery = Lib.removeClause(query, stageIndex, clause);
    updateQuery(nextQuery);
  };

  return (
    <ClauseStep
      color={color}
      items={expressions}
      renderName={renderExpressionName}
      readOnly={readOnly}
      renderPopover={({ item, index: expressionIndex, onClose }) =>
        !isWidgetLoaded ? null : (
          <ExpressionPopover
            query={query}
            stageIndex={stageIndex}
            expression={item}
            expressionIndex={expressionIndex}
            reportTimezone={reportTimezone}
            updateQuery={updateQuery}
            isCurrentQuery={isCurrentQuery}
            onClose={onClose}
            readOnly={readOnly}
          />
        )
      }
      isLastOpened={isLastOpened}
      onReorder={handleReorderExpression}
      onRemove={handleRemoveExpression}
    />
  );
};

type ExpressionPopoverProps = {
  query: Lib.Query;
  stageIndex: number;
  expression: Lib.ExpressionClause | undefined;
  expressionIndex: number | undefined;
  reportTimezone: string;
  updateQuery: NotebookQueryUpdate;
  isCurrentQuery: () => boolean;
  onClose: () => void;
  readOnly?: boolean;
};

function ExpressionPopover({
  query,
  stageIndex,
  expression,
  expressionIndex,
  reportTimezone,
  updateQuery,
  isCurrentQuery,
  onClose,
  readOnly,
}: ExpressionPopoverProps) {
  const expressionInfo = useMemo(
    () =>
      expression ? Lib.displayInfo(query, stageIndex, expression) : undefined,
    [query, stageIndex, expression],
  );

  const availableColumns = useMemo(
    () => Lib.expressionableColumns(query, stageIndex, expressionIndex),
    [query, stageIndex, expressionIndex],
  );

  const handleChangeClause = async (
    name: string,
    clause: Lib.ExpressionClause,
  ) => {
    const uniqueName = getUniqueClauseName(query, stageIndex, expression, name);
    const namedClause = Lib.withExpressionName(clause, uniqueName);
    const isUpdate = expression != null;

    if (isUpdate) {
      const nextQuery = Lib.replaceClause(
        query,
        stageIndex,
        expression,
        namedClause,
      );
      if (uniqueName === expressionInfo?.displayName) {
        updateQuery(nextQuery, { isInPlaceColumnChange: true });
        return;
      }

      const renamedQuery =
        await import("metabase/querying/components/FormulaEditor")
          .then(({ renameDependentFormulas }) =>
            renameDependentFormulas(
              query,
              nextQuery,
              stageIndex,
              expressionIndex !== undefined
                ? { type: "expression", index: expressionIndex }
                : undefined,
            ),
          )
          .then((result) => result.query)
          .catch((error) => {
            console.error(error);
            return nextQuery;
          });
      if (!isCurrentQuery()) {
        return;
      }
      updateQuery(renamedQuery, { isInPlaceColumnChange: true });
    } else {
      const nextQuery = Lib.expression(
        query,
        stageIndex,
        uniqueName,
        namedClause,
      );
      updateQuery(nextQuery);
    }
  };

  return (
    <ExpressionWidget
      query={query}
      stageIndex={stageIndex}
      expressionIndex={expressionIndex}
      availableColumns={availableColumns}
      name={expressionInfo?.displayName}
      clause={expression}
      withName
      onChangeClause={handleChangeClause}
      reportTimezone={reportTimezone}
      onClose={onClose}
      readOnly={readOnly}
    />
  );
}

const getUniqueClauseName = (
  query: Lib.Query,
  stageIndex: number,
  clause: Lib.ExpressionClause | undefined,
  name: string,
) => {
  // exclude the current clause so that it can be updated without renaming
  const queryWithoutCurrentClause =
    clause != null ? Lib.removeClause(query, stageIndex, clause) : query;
  const uniqueName = getUniqueExpressionName(
    queryWithoutCurrentClause,
    stageIndex,
    name,
  );
  return uniqueName;
};
