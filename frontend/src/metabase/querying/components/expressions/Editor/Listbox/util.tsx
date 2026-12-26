import {
  completionStatus,
  currentCompletions,
  selectedCompletionIndex,
} from "@codemirror/autocomplete";
import type { EditorState } from "@codemirror/state";
import { useMemo } from "react";
import { usePrevious } from "react-use";

import type { ExpressionSuggestion } from "metabase/querying/expressions";

export function useCompletions(state: EditorState) {
  const completions = useMemo(() => {
    return {
      status: completionStatus(state),
      // Unjustified type cast. FIXME
      options: (currentCompletions(state) ??
        []) as readonly ExpressionSuggestion[],
      selectedOption: selectedCompletionIndex(state),
    };
  }, [state]);

  const prevCompletions = usePrevious(completions) ?? completions;

  // when pending render the previous completions to avoid flickering, unless CodeMirror still
  // offers options from a source that already answered, so Enter accepts what the list shows
  const isWaitingForOptions =
    completions.status === "pending" && completions.options.length === 0;
  return isWaitingForOptions ? prevCompletions : completions;
}
