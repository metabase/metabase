import { type RefObject, useCallback, useState } from "react";

import type { CodeMirrorRef } from "metabase/common/components/CodeMirror";
import { getSnippetTemplate } from "metabase/querying/components/expressions/ExpressionListPanel";
import { insertSnippet } from "metabase/querying/expressions";
import type * as Lib from "metabase-lib";

export type ExpressionListState = {
  initialFunctionName?: Lib.DefinedClauseName;
  /** Changes on each request to open the list, so that it starts over. */
  key: number;
};

/**
 * The open state of the list of expressions, and how it changes the formula. Opening and using
 * the list never applies the formula.
 */
export function useExpressionList(editorRef: RefObject<CodeMirrorRef | null>) {
  const [state, setState] = useState<ExpressionListState | null>(null);

  const open = useCallback((initialFunctionName?: Lib.DefinedClauseName) => {
    setState((state) => ({ initialFunctionName, key: (state?.key ?? 0) + 1 }));
  }, []);

  const close = useCallback(() => {
    setState(null);
    editorRef.current?.view?.focus();
  }, [editorRef]);

  const toggle = useCallback(() => {
    if (state != null) {
      close();
    } else {
      open();
    }
  }, [state, open, close]);

  /** Replaces the selection, or the cursor, that the formula had before the list took the focus. */
  const insert = useCallback(
    (code: string) => {
      const view = editorRef.current?.view;
      if (view == null) {
        return;
      }
      const { from, to } = view.state.selection.main;
      insertSnippet(view, getSnippetTemplate(code), from, to);
      view.focus();
    },
    [editorRef],
  );

  return { state, open, close, toggle, insert };
}
