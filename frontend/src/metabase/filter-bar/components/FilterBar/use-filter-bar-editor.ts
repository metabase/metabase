import type { Editor } from "@tiptap/core";
import { useEditor, useEditorState } from "@tiptap/react";
import { useImperativeHandle, useMemo, useRef, useState } from "react";
import { useLatest } from "react-use";

import {
  type DraftSuggestion,
  type EditorContext,
  exitDraftAtCaret,
  hasFocusedValuePicker,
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
  focusHotkey,
  ref,
}: FilterBarProps<F>) => {
  const [suggestion, setSuggestion] = useState<DraftSuggestion<F> | null>(null);
  const { error, showError, settleErrors, resetErrors } = useFilterErrors();
  const { initialContent, emit, setValue, normalize } = useHostSync({
    defaultValue,
    adapter,
    onChange,
    onReplace: resetErrors,
  });

  const popoverKeyHandlerRef = useRef<KeyHandler | null>(null);

  const externalEditor = useExternalEditor(adapter);
  const openExternalEditor = externalEditor.open;
  const valuePicker = useValuePicker(adapter, popoverKeyHandlerRef);

  const adapterRef = useLatest(adapter);
  const editorContext = useMemo(
    (): EditorContext<F> => ({
      getAdapter: () => adapterRef.current,
      focusHotkey,
      openExternalEditor,
      onSuggestionChange: setSuggestion,
      onValuePickerChange: valuePicker.update,
      onPopoverKeyDown: (event) =>
        popoverKeyHandlerRef.current?.(event) ?? false,
    }),
    [adapterRef, focusHotkey, openExternalEditor, valuePicker.update],
  );
  const extensions = useMemo(
    () => createExtensions(editorContext),
    [editorContext],
  );

  const settleDocument = (editor: Editor) => {
    exitDraftAtCaret(editor, "commit");
    normalize(editor);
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
      if (!hasFocusedValuePicker(editor) && !externalEditor.isOpen) {
        settleDocument(editor);
      }
    },
  });

  useImperativeHandle(
    ref,
    () => ({
      setValue: (value) => {
        openExternalEditor(null);
        setValue(editor, value);
      },
      focus: () => {
        editor.view.focus();
        editor.commands.setTextSelection(editor.state.doc.content.size);
      },
    }),
    [editor, setValue, openExternalEditor],
  );

  const hasFilters = useEditorState({
    editor,
    selector: ({ editor }) => readTokens<F>(editor).flat().some(isPillToken),
  });

  const context = useMemo(
    () => ({
      formatValues: (treeIndex: number, parts: FilterParts) =>
        adapter.tree(treeIndex).formatValues(parts),
    }),
    [adapter],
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
      if (externalEditor.close(editor, { refocus })) {
        if (!refocus) {
          settleDocument(editor);
        }
        return;
      }
      if (!hasFocusedValuePicker(editor)) {
        return;
      }
      if (refocus) {
        exitDraftAtCaret(editor, "rollback");
        editor.commands.focus();
      } else {
        settleDocument(editor);
      }
    },
    externalEditor: externalEditor.render(editor),
    valuePicker: valuePicker.render(editor),
    context,
  };
};
