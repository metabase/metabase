import type { Editor } from "@tiptap/core";
import { useCallback, useRef, useState } from "react";
import { useLatest } from "react-use";

import { readTokens, replaceDocument, tokensToContent } from "../../editor";
import { isSameStages, tokensToTrees, treesToTokens } from "../../model";
import type { FilterBarAdapter, FilterStages } from "../../types";

type HostSyncOptions<F> = {
  defaultValue: FilterStages<F>;
  adapter: FilterBarAdapter<F>;
  onChange: (stages: FilterStages<F>) => void;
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
      const tokens = treesToTokens(result.stages, adapterRef.current);
      if (!isSameStages(syncedTokensRef.current, tokens)) {
        syncedTokensRef.current = tokens;
        onChangeRef.current(result.stages);
      }
    },
    [adapterRef, onChangeRef],
  );

  const setValue = useCallback(
    (editor: Editor, value: FilterStages<F>) => {
      const tokens = treesToTokens(value, adapterRef.current);
      syncedTokensRef.current = tokens;
      replaceDocument(editor, tokens, { emitUpdate: false });
      onReplaceRef.current(editor);
    },
    [adapterRef, onReplaceRef],
  );

  return { initialContent, emit, setValue };
};
