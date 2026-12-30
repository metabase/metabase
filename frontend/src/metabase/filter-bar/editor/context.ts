import type { Editor } from "@tiptap/core";

import type { FilterBarAdapter, KeyHandler } from "../types";

import type { DraftSuggestion } from "./draft/plugins/suggestion";
import type { ExternalEditorRequest, ValuePickerInfo } from "./draft/types";

export { getContext } from "./plugins/context";

/** Everything editor extensions need injected from the React side */
export type EditorContext<F> = {
  getAdapter: () => FilterBarAdapter<F>;
  focusHotkey?: string;
  openExternalEditor: (
    editor: Editor,
    request: ExternalEditorRequest<F>,
  ) => void;
  onSuggestionChange: (suggestion: DraftSuggestion<F> | null) => void;
  onValuePickerChange: (info: ValuePickerInfo | null) => void;
  onPopoverKeyDown: KeyHandler;
};
