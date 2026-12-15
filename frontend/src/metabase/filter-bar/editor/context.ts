import type { FilterBarAdapter, KeyHandler } from "../types";

import type { DraftSuggestion } from "./draft/plugins/suggestion";
import type { ExternalEditorRequest, ValuePickerInfo } from "./draft/types";

export { getExtensionContext } from "./plugins/context";

/** Everything editor extensions need injected from the React side */
export type ExtensionContext<F> = {
  getAdapter: () => FilterBarAdapter<F>;
  openExternalEditor: (request: ExternalEditorRequest<F>) => void;
  onSuggestionChange: (suggestion: DraftSuggestion<F> | null) => void;
  onValuePickerChange: (info: ValuePickerInfo | null) => void;
  onPopoverKeyDown: KeyHandler;
};
