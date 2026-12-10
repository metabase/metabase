import type {
  Completion as CodeMirrorCompletion,
  CompletionResult as CodeMirrorCompletionResult,
  CompletionContext,
} from "@codemirror/autocomplete";

import type * as Lib from "metabase-lib";
import type { IconName } from "metabase-types/api";

export type ExpressionSuggestion = CodeMirrorCompletion & {
  icon: IconName;
  matches?: [number, number][];
  column?: Lib.ColumnMetadata;
  /** The function that the option inserts, which gives its description. */
  clauseName?: Lib.DefinedClauseName;
  /** The alias that the search matched, when the label doesn't show why the option matches. */
  matchedAlias?: string;
  /** The heading of the group that starts with this option. */
  heading?: string;
};

export type CompletionResult = CodeMirrorCompletionResult & {
  options: ExpressionSuggestion[];
};

/** A completion source that answers right away. */
export type SyncCompletionSource = (
  context: CompletionContext,
) => CodeMirrorCompletionResult | null;
