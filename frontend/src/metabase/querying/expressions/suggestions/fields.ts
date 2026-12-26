import type { CompletionContext } from "@codemirror/autocomplete";

import { getColumnIcon } from "metabase/common/utils/columns";
import { isEmpty } from "metabase/utils/validate";
import * as Lib from "metabase-lib";

import { EDITOR_FK_SYMBOLS, formatIdentifier } from "../identifier";

import {
  getArgumentColumnFilter,
  getPlaceholderColumnFilter,
} from "./argument-type";
import { isOnPlaceholder } from "./placeholders";
import type { CompletionResult, ExpressionSuggestion } from "./types";
import { fuzzyMatcher, hasLettersInOrder, referenceTokenMatcher } from "./util";

export type Options = {
  query: Lib.Query;
  stageIndex: number;
  availableColumns: Lib.ColumnMetadata[];
  hasCodeAssistance?: boolean;
};

export function suggestFields({
  query,
  stageIndex,
  availableColumns,
  hasCodeAssistance = false,
}: Options) {
  const columnNames = new Map<Lib.ColumnMetadata, string>();
  const columns = availableColumns.map((column) => {
    const displayInfo = Lib.displayInfo(query, stageIndex, column);
    columnNames.set(column, displayInfo.displayName);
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
    return !isEmpty(fits)
      ? columns.filter((option) => fits(option.column))
      : columns;
  }

  return function (context: CompletionContext): CompletionResult | null {
    const source = context.state.doc.toString();
    const fittingColumns = getFittingColumns(source, context.pos);

    if (hasCodeAssistance && isOnPlaceholder(context.state)) {
      const { from, to } = context.state.selection.main;
      const fits = getPlaceholderColumnFilter(context.state.sliceDoc(from, to));
      const placeholderColumns = !isEmpty(fits)
        ? fittingColumns.filter((option) => fits(option.column))
        : fittingColumns;
      return suggestForPlaceholder(context, placeholderColumns);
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

    if (!hasCodeAssistance) {
      return { from: token.start, to: token.end, options };
    }
    return {
      from: token.start,
      to: token.end,
      options: options.filter((option) =>
        hasLettersInOrder(
          getMatchedText(
            option,
            option.column && columnNames.get(option.column),
            word,
          ),
          word,
        ),
      ),
      filter: false,
    };
  };
}

/**
 * The text of a column that the typed word must match: only the column's own name, so that
 * "date" doesn't match "Product → Category" through letters of the join name. A word that names
 * the join too, like "Product → Cat", matches the whole label.
 */
function getMatchedText(
  option: ExpressionSuggestion,
  name: string | undefined,
  word: string,
) {
  const namesJoin = EDITOR_FK_SYMBOLS.symbols.some((symbol) =>
    word.includes(symbol.trim()),
  );
  if (namesJoin || isEmpty(name)) {
    return option.displayLabel ?? option.label;
  }
  return name;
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
