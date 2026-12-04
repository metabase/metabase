import { useEditor, useEditorState } from "@tiptap/react";
import { useImperativeHandle, useMemo, useRef, useState } from "react";
import { useLatest } from "react-use";

import {
  type DraftSuggestion,
  normalizeDocument,
  readTokens,
} from "../../editor";
import { isPillToken } from "../../model";
import type { FilterBarProps, FilterParts } from "../../types";
import type { ListKeys } from "../FilterPopover/types";

import { createExtensions } from "./extensions";
import { useExternalEditor } from "./use-external-editor";
import { useFilterErrors } from "./use-filter-errors";
import { useHostSync } from "./use-host-sync";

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
  const externalEditor = useExternalEditor(adapter);

  const adapterRef = useLatest(adapter);
  const listKeysRef = useRef<ListKeys | null>(null);
  const extensions = useMemo(
    () =>
      createExtensions({
        getAdapter: () => adapterRef.current,
        openExternalEditor: externalEditor.open,
        onSuggestionChange: setSuggestion,
        onSuggestionKeyDown: (event) => listKeysRef.current?.(event) ?? false,
      }),
    [adapterRef, externalEditor.open, listKeysRef],
  );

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
      normalizeDocument<F>(editor);
      settleErrors(editor);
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
      formatValues: (stage: number, parts: FilterParts) =>
        adapter.stage(stage).formatValues(parts),
    }),
    [adapter],
  );

  return {
    editor,
    error,
    hasFilters,
    clear: () => {
      if (editor) {
        setValue(editor, []);
        onChange([]);
      }
    },
    suggestion,
    listKeysRef,
    dismissExternalEditor: () => externalEditor.dismiss(editor),
    externalEditor: externalEditor.render(editor),
    context,
  };
};
