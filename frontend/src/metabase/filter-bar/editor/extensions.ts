import type { AnyExtension } from "@tiptap/core";

import type { EditorContext } from "./context";
import { createDraftKeys } from "./draft/plugins/keys";
import { createDraftKeysBeforeSuggestion } from "./draft/plugins/keys-before-suggestion";
import { createDraftLifecycle } from "./draft/plugins/lifecycle";
import { createDraftPaste } from "./draft/plugins/paste";
import { createDraftPlaceholders } from "./draft/plugins/placeholders";
import { createDraftSuggestion } from "./draft/plugins/suggestion";
import { createDraftTyping } from "./draft/plugins/typing";
import { createDraftValuePicker } from "./draft/plugins/value-picker";
import { type NodeViews, createNodesDefinitions } from "./nodes/nodes";
import { createBlankClick } from "./plugins/blank-click";
import { createCaret } from "./plugins/caret";
import { createEditorContext } from "./plugins/context";
import { createDeleteSelection } from "./plugins/delete-selection";
import { createErrorHighlight } from "./plugins/error-highlight";
import { createHiddenThen } from "./plugins/hidden-then";
import { createFilterBarKeys } from "./plugins/keys";
import { createNoCut } from "./plugins/no-cut";
import { createNoUndo } from "./plugins/no-undo";
import { createParens } from "./plugins/parens";
import { createPrompt } from "./plugins/prompt";
import { createSelectionBounds } from "./plugins/selection";
import { createSelectionHighlight } from "./plugins/selection-highlight";
import { createTrailingThens } from "./plugins/trailing-thens";

type EditorExtensionsOptions<F> = {
  caretClassName: string;
  promptClassName: string;
  inputClassName?: string;
  nodeViews?: NodeViews;
  context: EditorContext<F>;
};

export const createEditorExtensions = <F>({
  caretClassName,
  promptClassName,
  inputClassName,
  nodeViews,
  context,
}: EditorExtensionsOptions<F>): AnyExtension[] => {
  return [
    createEditorContext(context),
    ...createNodesDefinitions({ inputClassName, nodeViews }),
    createNoUndo(),
    createNoCut(),
    createDeleteSelection(),
    createFilterBarKeys(),
    createParens(),
    createErrorHighlight(),
    createSelectionHighlight(),
    createHiddenThen(),
    createTrailingThens(),
    createBlankClick(),
    createCaret(caretClassName),
    createPrompt(promptClassName),
    createSelectionBounds(),
    createDraftLifecycle(),
    createDraftTyping(),
    createDraftPaste(),
    createDraftPlaceholders(),
    createDraftKeys(),
    createDraftSuggestion<F>(),
    createDraftKeysBeforeSuggestion(),
    createDraftValuePicker(),
  ];
};
