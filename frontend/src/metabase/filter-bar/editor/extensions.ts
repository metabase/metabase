import type { AnyExtension } from "@tiptap/core";
import { UndoRedo } from "@tiptap/extensions";

import type { FilterBarAdapter, KeyHandler } from "../types";

import { createDraftClick } from "./draft/plugins/click";
import { createDraftKeys } from "./draft/plugins/keys";
import { createDraftKeysBeforeSuggestion } from "./draft/plugins/keys-before-suggestion";
import { createDraftLifecycle } from "./draft/plugins/lifecycle";
import { createDraftPlaceholders } from "./draft/plugins/placeholders";
import {
  type DraftSuggestion,
  createDraftSuggestion,
} from "./draft/plugins/suggestion";
import { createDraftValuePicker } from "./draft/plugins/value-picker";
import type { ExternalEditorRequest, ValuePickerInfo } from "./draft/types";
import { type NodeViews, createNodesDefinitions } from "./nodes/nodes";
import { createBlankClick } from "./plugins/blank-click";
import { createCaret } from "./plugins/caret";
import { createErrorHighlight } from "./plugins/error-highlight";
import { createHiddenThen } from "./plugins/hidden-then";
import { createFilterBarKeys } from "./plugins/keys";
import { createParens } from "./plugins/parens";
import { createTrailingThens } from "./plugins/trailing-thens";

// Everything editor extensions need injected from the React side
export type ExtensionContext<F> = {
  getAdapter: () => FilterBarAdapter<F>;
  openExternalEditor: (request: ExternalEditorRequest<F>) => void;
  onSuggestionChange: (suggestion: DraftSuggestion<F> | null) => void;
  onValuePickerChange: (info: ValuePickerInfo | null) => void;
  onPopoverKeyDown: KeyHandler;
};

type EditorExtensionsOptions<F> = {
  caretClassName: string;
  inputClassName?: string;
  nodeViews?: NodeViews;
  context: ExtensionContext<F>;
};

export const createEditorExtensions = <F>({
  caretClassName,
  inputClassName,
  nodeViews,
  context,
}: EditorExtensionsOptions<F>): AnyExtension[] => {
  return [
    ...createNodesDefinitions({ inputClassName, nodeViews }),
    UndoRedo,
    createFilterBarKeys(),
    createParens(),
    createErrorHighlight(),
    createHiddenThen(),
    createTrailingThens(),
    createBlankClick(),
    createCaret(caretClassName),
    createDraftLifecycle(),
    createDraftPlaceholders(),
    createDraftKeys(),
    createDraftSuggestion(context),
    createDraftKeysBeforeSuggestion(context),
    createDraftValuePicker(context),
    createDraftClick(context),
  ];
};
