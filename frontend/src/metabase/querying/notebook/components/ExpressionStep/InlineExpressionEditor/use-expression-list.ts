import { type RefObject, useCallback, useState } from "react";

import type { CodeMirrorRef } from "metabase/common/components/CodeMirror";
import { insertSnippet } from "metabase/querying/expressions";
import type * as Lib from "metabase-lib";

export type ExpressionListPanelState = {
  initialFunctionName?: Lib.DefinedClauseName;
  key: number;
};

/** Opening and using the list of expressions never applies the formula. */
export function useExpressionList(editorRef: RefObject<CodeMirrorRef | null>) {
  const [panelState, setPanelState] = useState<ExpressionListPanelState | null>(
    null,
  );

  const open = useCallback((initialFunctionName?: Lib.DefinedClauseName) => {
    setPanelState((panelState) => ({
      initialFunctionName,
      key: (panelState?.key ?? 0) + 1,
    }));
  }, []);

  const close = useCallback(() => {
    setPanelState(null);
    editorRef.current?.view?.focus();
  }, [editorRef]);

  const toggle = useCallback(() => {
    if (panelState !== null) {
      close();
    } else {
      open();
    }
  }, [panelState, open, close]);

  const insert = useCallback(
    (template: string) => {
      const view = editorRef.current?.view;
      if (view === undefined) {
        return;
      }
      const { from, to } = view.state.selection.main;
      insertSnippet(view, template, from, to);
      view.focus();
    },
    [editorRef],
  );

  return { panelState, open, close, toggle, insert };
}
