import { type ReactNode, useState } from "react";
import { match } from "ts-pattern";
import { t } from "ttag";

import type { ExternalEditorProps } from "metabase/filter-bar";
import { DiagnosticError } from "metabase/querying/expressions";
import * as Lib from "metabase-lib";

import { toFilterClause } from "../query-to-trees";
import { replaceStageFilters } from "../trees-to-query";

import { CustomExpressionPopover } from "./CustomExpressionPopover";
import type { CustomExpressionEditorProps } from "./types";

/**
 * The formula of a filter. Stored multi-value `=` and `!=` filters have three or more
 * arguments and would print as `[A] = "x" = "y"`, which doesn't compile, so they become `in`.
 */
const toFormulaClause = (
  query: Lib.Query,
  stageIndex: number,
  filter: Lib.FilterClause,
): Lib.Expressionable => {
  const { operator, args, options } = Lib.expressionParts(
    query,
    stageIndex,
    filter,
  );
  const isMultiValue =
    (operator === "=" || operator === "!=") && args.length > 2;
  return isMultiValue
    ? Lib.expressionClause(operator === "=" ? "in" : "not-in", args, options)
    : filter;
};

type CustomExpressionProps = ExternalEditorProps<Lib.FilterClause> & {
  query: Lib.Query;
  stageIndex: number;
  onCreate?: () => void;
  /** Shows the editor outside the Bar's popover, e.g. with a portal */
  renderEditor?: (props: CustomExpressionEditorProps) => ReactNode;
};

export const CustomExpression = ({
  query,
  stageIndex,
  filter,
  previewChange,
  onChange,
  onClose,
  onBack,
  exitGuard,
  onCreate,
  renderEditor,
}: CustomExpressionProps) => {
  // read once, because the query can lose a column that the open formula uses
  const [clause] = useState(() =>
    filter ? toFormulaClause(query, stageIndex, filter) : undefined,
  );

  const getDraftQuery: CustomExpressionEditorProps["getDraftQuery"] = (
    query,
    { clause },
  ) =>
    match(previewChange(toFilterClause(query, stageIndex, clause)))
      .with({ type: "ok" }, ({ tree }) => ({
        query: replaceStageFilters(query, stageIndex, tree),
      }))
      .with(
        { type: "target-lost" },
        () =>
          new DiagnosticError(
            t`The filter that you're editing has changed. Copy your formula, then close the editor and try again.`,
          ),
      )
      .with(
        { type: "invalid" },
        () =>
          new DiagnosticError(
            t`Fix the other filters in the bar first, then apply this formula.`,
          ),
      )
      .exhaustive();

  const handleApply = (clause: Lib.ExpressionClause) => {
    onChange(toFilterClause(query, stageIndex, clause));
    if (!filter) {
      onCreate?.();
    }
  };

  const editorProps: CustomExpressionEditorProps = {
    query,
    stageIndex,
    clause,
    getDraftQuery,
    onApply: handleApply,
    onClose,
    onBack,
    exitGuard,
  };
  return renderEditor ? (
    renderEditor(editorProps)
  ) : (
    <CustomExpressionPopover {...editorProps} />
  );
};
