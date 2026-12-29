import type { Editor } from "@tiptap/core";
import { useCallback, useRef, useState } from "react";
import { useLatest } from "react-use";

import {
  normalizeDocument,
  readTokens,
  readTrees,
  replaceDocument,
  tokensToContent,
} from "../../editor";
import { isSameTokensByTree, treesToTokens } from "../../model";
import type { FilterBarAdapter, FilterTrees } from "../../types";

type HostSyncOptions<F> = {
  defaultValue: FilterTrees<F>;
  adapter: FilterBarAdapter<F>;
  onChange: (trees: FilterTrees<F>) => void;
  onReplace: (editor: Editor) => void;
};

export const useHostSync = <F>({
  defaultValue,
  adapter,
  onChange,
  onReplace,
}: HostSyncOptions<F>) => {
  const [initialTokens] = useState(() => treesToTokens(defaultValue, adapter));
  const [initialContent] = useState(() => tokensToContent(initialTokens));
  const syncedTokensRef = useRef(initialTokens);
  const adapterRef = useLatest(adapter);
  const onChangeRef = useLatest(onChange);
  const onReplaceRef = useLatest(onReplace);

  const sync = useCallback(
    (editor: Editor, trees = readTrees<F>(editor)) => {
      if (!trees) {
        return undefined;
      }
      const nextTokens = treesToTokens(trees, adapterRef.current);
      const isChanged = !isSameTokensByTree(
        syncedTokensRef.current,
        nextTokens,
      );
      const isDocumentStale = !isSameTokensByTree(
        readTokens<F>(editor),
        nextTokens,
      );
      syncedTokensRef.current = nextTokens;
      return { trees, nextTokens, isChanged, isDocumentStale };
    },
    [adapterRef],
  );

  const emit = useCallback(
    (editor: Editor, trees?: FilterTrees<F>) => {
      const result = sync(editor, trees);
      if (result?.isChanged) {
        onChangeRef.current(result.trees);
      }
    },
    [sync, onChangeRef],
  );

  const setValue = useCallback(
    (editor: Editor, value?: FilterTrees<F>) => {
      const result = sync(editor, value);
      if (result && (value || result.isDocumentStale)) {
        replaceDocument(editor, result.nextTokens, { emitUpdate: false });
      }
      onReplaceRef.current(editor);
    },
    [sync, onReplaceRef],
  );

  const normalize = useCallback(
    (editor: Editor) => {
      normalizeDocument<F>(editor);
      setValue(editor);
    },
    [setValue],
  );

  return { initialContent, emit, setValue, normalize };
};
