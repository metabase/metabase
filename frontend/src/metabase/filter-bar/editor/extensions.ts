import type { AnyExtension, Node, NodeViewRenderer } from "@tiptap/core";
import Text from "@tiptap/extension-text";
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
import {
  type ValuePickerInfo,
  createDraftValuePicker,
} from "./draft/plugins/value-picker";
import type { ExternalEditorRequest } from "./draft/types";
import {
  createColumnNode,
  createConnectorNode,
  createDocumentNode,
  createDraftInputNode,
  createDraftNode,
  createOperatorNode,
  createPillNode,
  createRangeAndNode,
  createThenNode,
  createValueNode,
} from "./nodes/nodes";
import { createBlankClick } from "./plugins/blank-click";
import { createCaret } from "./plugins/caret";
import { createErrorHighlight } from "./plugins/error-highlight";
import { createHiddenThen } from "./plugins/hidden-then";
import { createFilterBarKeys } from "./plugins/keys";
import { createParens } from "./plugins/parens";

type NodeViews = Partial<
  Record<
    | "pill"
    | "connector"
    | "then"
    | "draft"
    | "column"
    | "operator"
    | "value"
    | "rangeAnd",
    NodeViewRenderer
  >
>;

// Everything editor extensions need injected from the React side
export type ExtensionContext<F> = {
  getAdapter: () => FilterBarAdapter<F>;
  openExternalEditor: (request: ExternalEditorRequest<F>) => void;
  onSuggestionChange: (suggestion: DraftSuggestion<F> | null) => void;
  onSuggestionKeyDown: KeyHandler;
  onValuePickerChange: (info: ValuePickerInfo | null) => void;
  onValuePickerKeyDown: KeyHandler;
};

type EditorExtensionsOptions<F> = {
  caretClassName: string;
  inputClassName?: string;
  nodeViews?: NodeViews;
  context: ExtensionContext<F>;
};

const withView = (node: Node, view: NodeViewRenderer | undefined) =>
  view ? node.extend({ addNodeView: () => view }) : node;

export const createEditorExtensions = <F>({
  caretClassName,
  inputClassName,
  nodeViews = {},
  context,
}: EditorExtensionsOptions<F>): AnyExtension[] => {
  return [
    createDocumentNode(),
    Text,
    UndoRedo,
    withView(createPillNode(), nodeViews.pill),
    withView(createConnectorNode(), nodeViews.connector),
    withView(createThenNode(), nodeViews.then),
    withView(createDraftNode(), nodeViews.draft),
    createDraftInputNode().extend({
      renderHTML: () => ["span", { class: inputClassName }, 0],
    }),
    withView(createColumnNode(), nodeViews.column),
    withView(createOperatorNode(), nodeViews.operator),
    withView(createValueNode(), nodeViews.value),
    withView(createRangeAndNode(), nodeViews.rangeAnd),
    createFilterBarKeys(),
    createParens(),
    createErrorHighlight(),
    createHiddenThen(),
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
