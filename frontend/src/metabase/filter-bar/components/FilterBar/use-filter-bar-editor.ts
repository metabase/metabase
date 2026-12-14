import type { Editor } from "@tiptap/core";
import type { Node as PmNode } from "@tiptap/pm/model";
import { useEditor, useEditorState } from "@tiptap/react";
import { useImperativeHandle, useMemo, useRef, useState } from "react";
import { useLatest } from "react-use";

import {
  type DraftSuggestion,
  type ExtensionContext,
  abandonPickerDraft,
  handleNodeClick,
  hasFocusedValuePicker,
  normalizeDocument,
  readTokens,
} from "../../editor";
import { isPillToken } from "../../model";
import type { FilterBarProps, FilterParts, KeyHandler } from "../../types";

import { createExtensions } from "./extensions";
import { useExternalEditor } from "./use-external-editor";
import { useFilterErrors } from "./use-filter-errors";
import { useHostSync } from "./use-host-sync";
import { useValuePicker } from "./use-value-picker";

export const useFilterBarEditor = <F>({
  defaultValue = [],
  onChange,
  adapter,
  autoFocus = false,
  ref,
}: FilterBarProps<F>) => {
  const [suggestion, setSuggestion] = useState<DraftSuggestion<F> | null>(null);
  const { error, showError, settleErrors, resetErrors } = useFilterErrors();
  const { initialContent, emit, setValue } = useHostSync({
    defaultValue,
    adapter,
    onChange,
    onReplace: resetErrors,
  });

  const popoverKeyHandlerRef = useRef<KeyHandler | null>(null);

  const externalEditor = useExternalEditor(adapter);
  const valuePicker = useValuePicker(adapter, popoverKeyHandlerRef);

  const adapterRef = useLatest(adapter);
  const extensionContext = useMemo(
    (): ExtensionContext<F> => ({
      getAdapter: () => adapterRef.current,
      openExternalEditor: externalEditor.open,
      onSuggestionChange: setSuggestion,
      onValuePickerChange: valuePicker.update,
      onPopoverKeyDown: (event) =>
        popoverKeyHandlerRef.current?.(event) ?? false,
    }),
    [adapterRef, externalEditor.open, valuePicker.update],
  );
  const extensions = useMemo(
    () => createExtensions(extensionContext),
    [extensionContext],
  );

  const settleDocument = (editor: Editor) => {
    normalizeDocument<F>(editor);
    settleErrors(editor);
  };

  const editor = useEditor({
    extensions,
    content: initialContent,
    autofocus: autoFocus ? "end" : false,
    editorProps: { attributes: { spellcheck: "false" } },
    onUpdate: ({ editor }) => {
      emit(editor);
      showError(editor);
    },
    onBlur: ({ editor }) => {
      if (!hasFocusedValuePicker(editor)) {
        settleDocument(editor);
      }
    },
  });

  useImperativeHandle(
    ref,
    () => ({
      setValue: (value) => {
        setValue(editor, value);
      },
    }),
    [editor, setValue],
  );

  const hasFilters = useEditorState({
    editor,
    selector: ({ editor }) => readTokens<F>(editor).flat().some(isPillToken),
  });

  const context = useMemo(
    () => ({
      formatValues: (treeIndex: number, parts: FilterParts) =>
        adapter.tree(treeIndex).formatValues(parts),
      onNodeClick: (
        editor: Editor,
        node: PmNode,
        pos: number,
        event: MouseEvent,
      ) => handleNodeClick(extensionContext, editor, node, pos, event),
    }),
    [adapter, extensionContext],
  );

  return {
    editor,
    error,
    hasFilters,
    clear: () => {
      setValue(editor, []);
      onChange([]);
    },
    suggestion,
    popoverKeyHandlerRef,
    dismissPopover: ({ refocus }: { refocus: boolean }) => {
      if (
        externalEditor.close(editor, { refocus }) ||
        !hasFocusedValuePicker(editor)
      ) {
        return;
      }
      abandonPickerDraft(editor);
      if (refocus) {
        editor.commands.focus();
      } else {
        settleDocument(editor);
      }
    },
    externalEditor: externalEditor.render(editor),
    valuePicker: valuePicker.render(editor, extensionContext),
    context,
  };
};
