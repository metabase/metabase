import type { CompletionContext } from "@codemirror/autocomplete";

import { getColumnIcon } from "metabase/common/utils/columns";
import * as Lib from "metabase-lib";

import { formatIdentifier } from "../identifier";

import { getArgumentColumnFilter } from "./argument-type";
import { isOnPlaceholder } from "./placeholders";
import type { CompletionResult, ExpressionSuggestion } from "./types";
import { fuzzyMatcher, referenceTokenMatcher } from "./util";

export type Options = {
  query: Lib.Query;
  stageIndex: number;
  availableColumns: Lib.ColumnMetadata[];
  /** Only suggests the columns that fit the function argument at the cursor. */
  hasCodeAssistance?: boolean;
};

export function suggestFields({
  query,
  stageIndex,
  availableColumns,
  hasCodeAssistance = false,
}: Options) {
  const columns = availableColumns.map((column) => {
    const displayInfo = Lib.displayInfo(query, stageIndex, column);
    return {
      type: "field",
      label: formatIdentifier(displayInfo.longDisplayName),
      displayLabel: displayInfo.longDisplayName,
      icon: getColumnIcon(column),
      column,
    };
  });

  if (!columns || columns.length === 0) {
    return null;
  }

  const matchToken = referenceTokenMatcher(columns);
  const matchAllColumns = fuzzyMatcher(columns);

  function getFittingColumns(source: string, pos: number) {
    const fits = hasCodeAssistance
      ? getArgumentColumnFilter(source, pos)
      : null;
    return fits != null
      ? columns.filter((option) => fits(option.column))
      : columns;
  }

  return function (context: CompletionContext): CompletionResult | null {
    const source = context.state.doc.toString();
    const fittingColumns = getFittingColumns(source, context.pos);

    if (hasCodeAssistance && isOnPlaceholder(context.state)) {
      return suggestForPlaceholder(context, fittingColumns);
    }

    const token = matchToken(source, context.pos);

    if (!token) {
      return null;
    }

    const word = token.text.replace(/^\[/, "").replace(/\]$/, "");
    if (word === "") {
      return {
        from: token.start,
        to: token.end,
        options: fittingColumns,
        filter: false,
      };
    }

    const matcher =
      fittingColumns === columns
        ? matchAllColumns
        : fuzzyMatcher(fittingColumns);
    const options = matcher(word);

    return {
      from: token.start,
      to: token.end,
      options,
    };
  };
}

/** A placeholder isn't a search word: every fitting column can replace it. */
function suggestForPlaceholder(
  context: CompletionContext,
  columns: ExpressionSuggestion[],
): CompletionResult | null {
  if (columns.length === 0) {
    return null;
  }
  const { from, to } = context.state.selection.main;
  return {
    from,
    to,
    options: columns.map((option) => ({ ...option, matches: undefined })),
    filter: false,
  };
}
