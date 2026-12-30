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
  readTrees,
} from "../../editor";
import {
  emptyTree,
  getPillFilters,
  getTreeFilters,
  isEmptyTree,
  isPillToken,
} from "../../model";
import type {
  FilterBarAdapter,
  FilterBarProps,
  FilterParts,
  FilterTree,
  FilterTrees,
  IsFilterLocked,
  KeyHandler,
} from "../../types";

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
  const valuePicker = useValuePicker(adapter, popoverKeyHandlerRef);

  const adapterRef = useLatest(adapter);
  const editorContext = useMemo(
    (): EditorContext<F> => ({
      getAdapter: () => adapterRef.current,
      focusHotkey,
      openExternalEditor: externalEditor.open,
      onSuggestionChange: setSuggestion,
      onValuePickerChange: valuePicker.update,
      onPopoverKeyDown: (event) =>
        popoverKeyHandlerRef.current?.(event) ?? false,
    }),
    [adapterRef, focusHotkey, externalEditor.open, valuePicker.update],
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
        setValue(editor, value);
      },
      focus: () => {
        editor.view.focus();
        editor.commands.setTextSelection(editor.state.doc.content.size);
      },
    }),
    [editor, setValue],
  );

  const tokensByTree = useEditorState({
    editor,
    selector: ({ editor }) => readTokens<F>(editor),
  });
  const filtersByTree = useMemo(
    () => tokensByTree.map(getPillFilters),
    [tokensByTree],
  );
  const hasFilters =
    tokensByTree.some((tokens, treeIndex) => {
      const isLocked = adapter.tree(treeIndex).isLocked;
      const treeFilters = filtersByTree[treeIndex] ?? [];
      return tokens.some(
        (token) =>
          isPillToken(token) &&
          !(isLocked?.(token.filter, treeFilters) ?? false),
      );
    }) ||
    (error != null && tokensByTree.some((tokens) => tokens.length > 0));

  const context = useMemo(
    () => ({
      formatValues: (treeIndex: number, parts: FilterParts) =>
        adapter.tree(treeIndex).formatValues(parts),
      isLocked: (treeIndex: number, filter: unknown) => {
        const treeFilters = filtersByTree[treeIndex] ?? [];
        return treeFilters.some(
          (candidate) =>
            candidate === filter &&
            (adapter.tree(treeIndex).isLocked?.(candidate, treeFilters) ??
              false),
        );
      },
    }),
    [adapter, filtersByTree],
  );

  const clear = () => {
    const nextTrees = getRemainingTreesAfterClear(editor, adapterRef.current);
    setValue(editor, nextTrees);
    onChange(nextTrees);
  };

  return {
    editor,
    error,
    hasFilters,
    clear,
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

const selectKeptLeafIndices = <F>(
  leaves: readonly F[],
  isLocked: IsFilterLocked<F>,
): Set<number> => {
  const initialIndices = leaves.map((_, index) => index);
  const keptIndices = leaves.reduceRight<number[]>(
    (remaining, leaf, index) =>
      isLocked(
        leaf,
        remaining.map((leafIndex) => leaves[leafIndex]),
      )
        ? remaining
        : remaining.filter((leafIndex) => leafIndex !== index),
    initialIndices,
  );
  return new Set(keptIndices);
};

const pruneTreeToLeafIndices = <F>(
  tree: FilterTree<F>,
  keptIndices: ReadonlySet<number>,
  counter: { index: number },
): FilterTree<F> | null => {
  if (tree.type === "leaf") {
    const leafIndex = counter.index;
    counter.index += 1;
    return keptIndices.has(leafIndex) ? tree : null;
  }
  const children = tree.children
    .map((child) => pruneTreeToLeafIndices(child, keptIndices, counter))
    .filter((child) => child !== null);
  return children.length > 0 ? { type: tree.type, children } : null;
};

const keepLockedInTree = <F>(
  tree: FilterTree<F>,
  isLocked: IsFilterLocked<F>,
): FilterTree<F> | null => {
  const keptIndices = selectKeptLeafIndices(getTreeFilters(tree), isLocked);
  return keptIndices.size > 0
    ? pruneTreeToLeafIndices(tree, keptIndices, { index: 0 })
    : null;
};

const getRemainingTreesAfterClear = <F>(
  editor: Editor,
  adapter: FilterBarAdapter<F>,
): FilterTrees<F> => {
  const trees = readTrees<F>(editor);
  if (trees) {
    const remaining: FilterTrees<F> = trees.map((tree, treeIndex) => {
      const isLocked = adapter.tree(treeIndex).isLocked;
      return isLocked
        ? (keepLockedInTree(tree, isLocked) ?? emptyTree<F>())
        : emptyTree<F>();
    });
    return remaining.every(isEmptyTree) ? [] : remaining;
  }
  const lockedByTree = readTokens<F>(editor).map((tokens, treeIndex) => {
    const isLocked = adapter.tree(treeIndex).isLocked;
    if (!isLocked) {
      return emptyTree<F>();
    }
    const pillTokens = tokens.filter(isPillToken);
    const keptIndices = selectKeptLeafIndices(
      pillTokens.map((token) => token.filter),
      isLocked,
    );
    const children = pillTokens
      .filter((_, index) => keptIndices.has(index))
      .map((token) => ({ type: "leaf" as const, filter: token.filter }));
    return children.length > 0
      ? { type: "and" as const, children }
      : emptyTree<F>();
  });
  return lockedByTree.every(isEmptyTree) ? [] : lockedByTree;
};
