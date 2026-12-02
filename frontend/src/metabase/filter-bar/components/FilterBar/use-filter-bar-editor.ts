import { useEditor, useEditorState } from "@tiptap/react";
import {
  useCallback,
  useImperativeHandle,
  useMemo,
  useRef,
  useState,
} from "react";
import { useLatest } from "react-use";

import { type DraftSuggestion, readTokens } from "../../editor";
import { isPillToken } from "../../model";
import type { FilterBarProps, FilterParts } from "../../types";
import type { ListKeys } from "../SuggestionList/SuggestionList";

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
  const listKeysRef = useRef<ListKeys | null>(null);
  const adapterRef = useLatest(adapter);
  const { error, showError, settleErrors, resetErrors } = useFilterErrors<F>();
  const { initialContent, emit, setValue } = useHostSync({
    defaultValue,
    adapter,
    onChange,
    onReplace: resetErrors,
  });
  const externalEditor = useExternalEditor(adapter);

  const getAdapter = useCallback(() => adapterRef.current, [adapterRef]);
  const handleSuggestionKeyDown = useCallback(
    (event: KeyboardEvent) => listKeysRef.current?.(event) ?? false,
    [],
  );
  const extensions = useMemo(
    () =>
      createExtensions({
        getAdapter,
        openExternalEditor: externalEditor.open,
        onSuggestionChange: setSuggestion,
        onSuggestionKeyDown: handleSuggestionKeyDown,
      }),
    [getAdapter, externalEditor.open, handleSuggestionKeyDown],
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
    onBlur: ({ editor }) => settleErrors(editor),
  });

  useImperativeHandle(
    ref,
    () => ({
      setValue: (value) => {
        if (editor) {
          setValue(editor, value);
        }
      },
    }),
    [editor, setValue],
  );

  const hasFilters = useEditorState({
    editor,
    selector: ({ editor }) =>
      editor ? readTokens<F>(editor).flat().some(isPillToken) : false,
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
    getExternalEditorRect: () => externalEditor.getRect(editor),
    dismissExternalEditor: () => externalEditor.dismiss(editor),
    externalEditor: externalEditor.render(editor),
    context,
  };
};
