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
  clauseName?: Lib.DefinedClauseName;
  matchedAlias?: string;
  heading?: string;
};

export type CompletionResult = CodeMirrorCompletionResult & {
  options: ExpressionSuggestion[];
};

export type SyncCompletionSource = (
  context: CompletionContext,
) => CodeMirrorCompletionResult | null;
