import type { CompletionSection } from "@codemirror/autocomplete";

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
  if (option.clauseName != null) {
    return SUGGESTION_SECTIONS.functions;
  }
  if (option.column != null) {
    return SUGGESTION_SECTIONS.columns;
  }
  return SUGGESTION_SECTIONS.other;
}

/** The name of the group of an option, or undefined when it has none. */
export function getSectionName({ section }: ExpressionSuggestion) {
  return typeof section === "string" ? section : section?.name;
}

/** Puts every option of a source in its group. */
export function inSections(source: SyncCompletionSource): SyncCompletionSource {
  return (context) => {
    const result = source(context);
    if (result == null) {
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
