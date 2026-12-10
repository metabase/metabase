import type { Editor } from "@tiptap/core";
import { useCallback, useRef, useState } from "react";
import { useLatest } from "react-use";

import { readTokens, replaceDocument, tokensToContent } from "../../editor";
import { isSameTokensByTree, tokensToTrees, treesToTokens } from "../../model";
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

  const emit = useCallback(
    (editor: Editor) => {
      const result = tokensToTrees(readTokens<F>(editor));
      if (result.type !== "ok") {
        return;
      }
      const tokens = treesToTokens(result.trees, adapterRef.current);
      if (!isSameTokensByTree(syncedTokensRef.current, tokens)) {
        syncedTokensRef.current = tokens;
        onChangeRef.current(result.trees);
      }
    },
    [adapterRef, onChangeRef],
  );

  const setValue = useCallback(
    (editor: Editor, value: FilterTrees<F>) => {
      const tokens = treesToTokens(value, adapterRef.current);
      syncedTokensRef.current = tokens;
      replaceDocument(editor, tokens, { emitUpdate: false });
      onReplaceRef.current(editor);
    },
    [adapterRef, onReplaceRef],
  );

  return { initialContent, emit, setValue };
};
