import { type ReactNode, useState } from "react";
import { t } from "ttag";

import type { ExternalEditorProps } from "metabase/filter-bar";
import type {
  FormulaDraft,
  FormulaDraftQuery,
} from "metabase/querying/components/expressions/FormulaDraftEditor";
import {
  DiagnosticError,
  type ExpressionError,
} from "metabase/querying/expressions";
import * as Lib from "metabase-lib";

import { toFilterClause } from "./query-to-trees";
import { replaceStageFilters } from "./trees-to-query";

export type CustomExpressionEditorProps = {
  query: Lib.Query;
  stageIndex: number;
  clause: Lib.Expressionable | undefined;
  getDraftQuery: (
    query: Lib.Query,
    draft: FormulaDraft,
  ) => FormulaDraftQuery | ExpressionError;
  onApply: (draft: FormulaDraft) => void;
  onClose: () => void;
};

/** Shows custom expressions outside the popover of the bar */
export type CustomExpressionHost = {
  beforeOpen: (open: () => void) => void;
  renderEditor: (props: CustomExpressionEditorProps) => ReactNode;
};

/**
 * Stored `=` and `!=` filters can have several values. They would print as
 * `[A] = "x" = "y"`, which doesn't compile, so they become `in` and `not-in`.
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
  const hasSeveralValues =
    (operator === "=" || operator === "!=") && args.length > 2;
  return hasSeveralValues
    ? Lib.expressionClause(operator === "=" ? "in" : "not-in", args, options)
    : filter;
};

type CustomExpressionProps = ExternalEditorProps<Lib.FilterClause> & {
  query: Lib.Query;
  stageIndex: number;
  onCreate?: () => void;
  renderEditor: CustomExpressionHost["renderEditor"];
};

export const CustomExpression = ({
  query,
  stageIndex,
  filter,
  previewChange,
  onChange,
  onClose,
  onCreate,
  renderEditor,
}: CustomExpressionProps) => {
  // read once, because the query can lose a column that the open formula uses
  const [clause] = useState(
    () => filter && toFormulaClause(query, stageIndex, filter),
  );

  return renderEditor({
    query,
    stageIndex,
    clause,
    getDraftQuery: (query, { clause }) => {
      const tree = previewChange(toFilterClause(query, stageIndex, clause));
      return tree
        ? { query: replaceStageFilters(query, stageIndex, tree) }
        : new DiagnosticError(
            t`The filters in the bar have changed or are incomplete. Fix them, or copy your formula and start again.`,
          );
    },
    onApply: ({ clause }) => {
      onChange(toFilterClause(query, stageIndex, clause));
      if (!filter) {
        onCreate?.();
      }
    },
    onClose,
  });
};
