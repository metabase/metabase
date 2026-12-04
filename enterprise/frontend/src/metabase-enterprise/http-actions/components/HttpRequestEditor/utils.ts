import type {
  CompletionContext,
  CompletionResult,
} from "@codemirror/autocomplete";

import { getPlaceholderSuggestions } from "../../utils";

/** A CodeMirror completion source that completes the `{{placeholder}}` being typed with what `getOptions` returns. */
export function getPlaceholderCompletionSource(
  getOptions: () => readonly string[],
) {
  return (context: CompletionContext): CompletionResult | null => {
    const line = context.state.doc.lineAt(context.pos);
    const suggestions = getPlaceholderSuggestions(
      line.text.slice(0, context.pos - line.from),
      getOptions(),
    );
    if (suggestions === null) {
      return null;
    }
    return {
      from: line.from + suggestions.from,
      options: suggestions.options.map((option) => ({
        label: `{{${option}}}`,
      })),
      filter: false,
    };
  };
}
