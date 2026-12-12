import type { CompletionSection } from "@codemirror/autocomplete";

import { isEmpty } from "metabase/utils/validate";

import type { ExpressionSuggestion, SyncCompletionSource } from "./types";

/**
 * The groups of the suggestions, in this order: functions, columns, then the other options, like
 * metrics and segments. CodeMirror sorts the options by group first, so the keyboard order is the
 * order on screen.
 */
export const SUGGESTION_SECTIONS = {
  functions: { name: "functions", rank: 0 },
  columns: { name: "columns", rank: 1 },
  other: { name: "other", rank: 2 },
} satisfies Record<string, CompletionSection>;

function getSection(option: Partial<ExpressionSuggestion>): CompletionSection {
  if (!isEmpty(option.clauseName)) {
    return SUGGESTION_SECTIONS.functions;
  }
  if (!isEmpty(option.column)) {
    return SUGGESTION_SECTIONS.columns;
  }
  return SUGGESTION_SECTIONS.other;
}

export function getSectionName({ section }: ExpressionSuggestion) {
  return typeof section === "string" ? section : section?.name;
}

export function inSections(source: SyncCompletionSource): SyncCompletionSource {
  return (context) => {
    const result = source(context);
    if (isEmpty(result)) {
      return null;
    }
    return {
      ...result,
      options: result.options.map((option) => ({
        ...option,
        section: getSection(option),
      })),
    };
  };
}
