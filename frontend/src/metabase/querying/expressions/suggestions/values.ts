import {
  type CompletionContext,
  type CompletionSource,
  completionStatus,
  startCompletion,
} from "@codemirror/autocomplete";
import type { EditorState, Extension } from "@codemirror/state";
import { EditorView, type ViewUpdate } from "@codemirror/view";
import { c } from "ttag";

import { memoize } from "metabase/utils/memoize";
import * as Lib from "metabase-lib";

import { getMBQLName } from "../clause";
import { EDITOR_FK_SYMBOLS, getDisplayNameWithSeparator } from "../identifier";
import {
  BOOLEAN,
  CALL,
  COMMA,
  END_OF_INPUT,
  EQUALITY,
  FIELD,
  GROUP,
  GROUP_CLOSE,
  IDENTIFIER,
  LOGICAL_AND,
  LOGICAL_NOT,
  LOGICAL_OR,
  NUMBER,
  STRING,
  type Token,
  lexify,
} from "../pratt";
import { resolver } from "../resolver";
import {
  STRING_LITERAL_DEFAULT_QUOTE,
  type StartDelimiter,
  quoteString,
  unquoteString,
} from "../string";

import { isOnPlaceholder } from "./placeholders";
import { SUGGESTION_SECTIONS } from "./sections";
import type { CompletionResult, ExpressionSuggestion } from "./types";

/** Resolves to the text values of the column that match `search`, the best matches first. */
export type GetColumnValues = (
  column: Lib.ColumnMetadata,
  search: string,
  signal: AbortSignal,
) => Promise<string[]>;

const MAX_COLUMN_VALUES = 20;

const SINGLE_VALUE_FUNCTIONS: ReadonlySet<string> = new Set([
  "contains",
  "does-not-contain",
  "starts-with",
  "ends-with",
]);
const MULTIPLE_VALUE_FUNCTIONS: ReadonlySet<string> = new Set(["in", "not-in"]);

const TOKENS_BEFORE_COMPARED_FIELD = new Set([
  GROUP,
  COMMA,
  LOGICAL_AND,
  LOGICAL_OR,
  LOGICAL_NOT,
]);

const TOKENS_AFTER_EMPTY_VALUE = new Set([
  GROUP_CLOSE,
  COMMA,
  LOGICAL_AND,
  LOGICAL_OR,
]);

const WORD_TOKENS = new Set([IDENTIFIER, CALL, FIELD, NUMBER, BOOLEAN, STRING]);

type ValuePosition = {
  columnName: string;
  from: number;
  to: number;
  search: string;
  quote: StartDelimiter;
};

type Options = {
  query: Lib.Query;
  stageIndex: number;
  expressionMode: Lib.ExpressionMode;
  availableColumns: Lib.ColumnMetadata[];
  getColumnValues?: GetColumnValues;
};

type ColumnValueSuggestions = {
  source: CompletionSource;
  openInEmptyQuotes: Extension;
};

type TextColumnFinder = ReturnType<typeof textColumnFinder>;

export function suggestColumnValues(
  options: Options,
): ColumnValueSuggestions | null {
  const { getColumnValues } = options;
  if (getColumnValues === undefined) {
    return null;
  }
  // built on first use, because it reads the display info of every column
  const getTextColumnFinder = memoize(() => textColumnFinder(options));
  return {
    source: valueSource(getColumnValues, getTextColumnFinder),
    openInEmptyQuotes: openInEmptyQuotes(getTextColumnFinder),
  };
}

function valueSource(
  getColumnValues: GetColumnValues,
  getTextColumnFinder: () => TextColumnFinder,
): CompletionSource {
  return async function (
    context: CompletionContext,
  ): Promise<CompletionResult | null> {
    if (isOnPlaceholder(context.state)) {
      return null;
    }
    const position = getValuePosition(
      context.state.doc.toString(),
      context.pos,
    );
    if (position === null) {
      return null;
    }
    const match = getTextColumnFinder()(position.columnName);
    if (match === null) {
      return null;
    }

    const controller = new AbortController();
    context.addEventListener("abort", () => controller.abort(), {
      onDocChange: true,
    });
    const matchingValues = await getColumnValues(
      match.column,
      position.search,
      controller.signal,
    );
    const values = matchingValues
      .filter((value) => canQuote(value, position.quote))
      .slice(0, MAX_COLUMN_VALUES);
    if (context.aborted || values.length === 0) {
      return null;
    }

    const search = position.search.toLowerCase();
    const options = values.map(
      (value, index): ExpressionSuggestion => ({
        type: "value",
        label: quoteString(value, position.quote),
        displayLabel: value,
        icon: "string",
        section: SUGGESTION_SECTIONS.other,
        matches: getMatches(value, search),
        heading:
          index === 0
            ? c("{0} is the name of a column").t`Values of ${match.displayName}`
            : undefined,
      }),
    );
    return { from: position.from, to: position.to, options, filter: false };
  };
}

/**
 * Opens the values when the cursor moves into empty quotes, as in `[Plan] = '|'`, where no typed
 * text would open them. A keyboard move to another line doesn't open them, because the list would
 * take the next ArrowUp, ArrowDown or Enter.
 */
function openInEmptyQuotes(
  getTextColumnFinder: () => TextColumnFinder,
): Extension {
  return EditorView.updateListener.of((update) => {
    const { view, state } = update;
    const { head, empty } = state.selection.main;
    const isCaretMove = update.selectionSet && !update.docChanged && empty;
    const canOpen =
      isCaretMove &&
      (isPointerSelection(update) || isSameLineMove(update)) &&
      view.hasFocus &&
      completionStatus(state) === null &&
      isBetweenQuotes(state, head);
    if (!canOpen) {
      return;
    }
    const position = getValuePosition(state.doc.toString(), head);
    const isEmptyValue =
      position !== null &&
      position.from === head - 1 &&
      position.to === head + 1;
    if (isEmptyValue && getTextColumnFinder()(position.columnName) !== null) {
      startCompletion(view);
    }
  });
}

function isPointerSelection(update: ViewUpdate) {
  return update.transactions.some((transaction) =>
    transaction.isUserEvent("select.pointer"),
  );
}

function isSameLineMove({ startState, state }: ViewUpdate) {
  const { doc } = state;
  return (
    doc.lineAt(startState.selection.main.head).number ===
    doc.lineAt(state.selection.main.head).number
  );
}

function isBetweenQuotes(state: EditorState, pos: number) {
  const quotes = state.sliceDoc(pos - 1, pos + 1);
  return quotes === "''" || quotes === '""';
}

/**
 * Finds a column the way the compiler does, so a value is only suggested for the column that the
 * formula compares it to. A name that matches more than one column, with any separator that the
 * compiler accepts, finds nothing.
 */
function textColumnFinder(options: Options) {
  const { query, stageIndex, availableColumns } = options;
  const resolve = resolver(options);
  const columns = availableColumns.map((column) => {
    const info = Lib.displayInfo(query, stageIndex, column);
    return {
      column,
      displayName: info.displayName,
      names: new Set(
        EDITOR_FK_SYMBOLS.symbols.map((separator) =>
          getDisplayNameWithSeparator(
            info.longDisplayName,
            separator,
          ).toLowerCase(),
        ),
      ),
    };
  });

  const resolveName = (name: string) => {
    try {
      return resolve("string", name);
    } catch {
      return null;
    }
  };

  return function (name: string) {
    const dimension = resolveName(name);
    const match = columns.find(({ column }) => column === dimension);
    if (match === undefined || !Lib.isStringOrStringLike(match.column)) {
      return null;
    }
    const typedName = name.toLowerCase();
    const isAmbiguous =
      columns.filter(({ names }) => names.has(typedName)).length > 1;
    return isAmbiguous ? null : match;
  };
}

/** Some texts, like `C:\temp` or a trailing backslash, would read back as a different text. */
function canQuote(value: string, quote: StartDelimiter) {
  return unquoteString(quoteString(value, quote), quote) === value;
}

function getMatches(value: string, search: string): [number, number][] {
  const start = search === "" ? -1 : value.toLowerCase().indexOf(search);
  return start >= 0 ? [[start, start + search.length - 1]] : [];
}

/**
 * The value at the cursor when the formula compares it to a column, as in `[Status] = "can"`,
 * `[Status] = can` or `contains([City], "San")`.
 */
function getValuePosition(source: string, pos: number): ValuePosition | null {
  const tokens = lexify(source).filter((token) => token.type !== END_OF_INPUT);
  const index = tokens.findIndex(
    (token) => token.start < pos && pos <= token.end,
  );
  const token = index >= 0 ? tokens[index] : undefined;
  const isValueToken = token?.type === STRING || token?.type === IDENTIFIER;
  if (token !== undefined && !isValueToken) {
    return null;
  }

  const before =
    token !== undefined
      ? tokens.slice(0, index)
      : tokens.filter((token) => token.end <= pos);
  const previous = before.at(-1);
  const next = tokens.find((token) => token.start >= pos);
  const isEmptyValue =
    previous !== undefined &&
    source.slice(previous.end, pos).trim() === "" &&
    (next === undefined || TOKENS_AFTER_EMPTY_VALUE.has(next.type));
  if (token === undefined && !isEmptyValue) {
    return null;
  }

  const columnName = getComparedColumnName(before);
  if (columnName === null) {
    return null;
  }

  if (token === undefined) {
    return {
      columnName,
      from: pos,
      to: pos,
      search: "",
      quote: STRING_LITERAL_DEFAULT_QUOTE,
    };
  }
  if (token.type === IDENTIFIER) {
    return {
      columnName,
      from: token.start,
      to: token.end,
      search: source.slice(token.start, pos),
      quote: STRING_LITERAL_DEFAULT_QUOTE,
    };
  }
  return getStringPosition(source, pos, token, tokens[index + 1], columnName);
}

function getStringPosition(
  source: string,
  pos: number,
  token: Token,
  nextToken: Token | undefined,
  columnName: string,
): ValuePosition | null {
  const quote = token.text[0];
  if (quote !== '"' && quote !== "'") {
    return null;
  }
  // in `"Sa and [City] = "Boston"`, the quote before Boston opens a value, it doesn't close one
  const isOpeningQuoteOfNextValue =
    nextToken !== undefined && WORD_TOKENS.has(nextToken.type);
  const isClosed =
    isClosedString(token.text, quote) && !isOpeningQuoteOfNextValue;
  if (isClosed && pos === token.end) {
    return null;
  }
  return {
    columnName,
    from: token.start,
    // an unclosed string runs to the end of the line, and the text after the cursor must stay
    to: isClosed ? token.end : pos,
    search: unquoteString(source.slice(token.start, pos), quote),
    quote,
  };
}

function isClosedString(text: string, quote: string) {
  const body = text.slice(1, -1);
  const trailingBackslashes = body.length - body.replace(/\\+$/, "").length;
  return (
    text.length > 1 && text.endsWith(quote) && trailingBackslashes % 2 === 0
  );
}

function getComparedColumnName(before: Token[]): string | null {
  const previous = before.at(-1);
  if (previous?.type === EQUALITY) {
    const field = before.at(-2);
    const beforeField = before.at(-3);
    const isWholeOperand =
      beforeField === undefined ||
      TOKENS_BEFORE_COMPARED_FIELD.has(beforeField.type);
    return field?.type === FIELD && isWholeOperand
      ? (field.value ?? null)
      : null;
  }
  if (previous?.type !== COMMA) {
    return null;
  }
  return getFunctionColumnName(before);
}

/** The column in the first argument of a function such as `contains`, for the value after a comma. */
function getFunctionColumnName(before: Token[]): string | null {
  let depth = 0;
  let commas = 0;
  for (let i = before.length - 1; i >= 0; i--) {
    const token = before[i];
    if (token.type === GROUP_CLOSE) {
      depth++;
    } else if (token.type === GROUP && depth > 0) {
      depth--;
    } else if (token.type === COMMA && depth === 0) {
      commas++;
    } else if (token.type === GROUP) {
      const call = before[i - 1];
      const field = before[i + 1];
      const isFieldArgument =
        field?.type === FIELD && before[i + 2]?.type === COMMA;
      const name = call?.type === CALL ? getMBQLName(call.text) : undefined;
      const takesValue =
        name !== undefined &&
        (MULTIPLE_VALUE_FUNCTIONS.has(name) ||
          (SINGLE_VALUE_FUNCTIONS.has(name) && commas === 1));
      return isFieldArgument && takesValue ? (field.value ?? null) : null;
    }
  }
  return null;
}
