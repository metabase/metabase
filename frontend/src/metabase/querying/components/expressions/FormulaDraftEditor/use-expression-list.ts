import { type RefObject, useCallback, useRef, useState } from "react";

import type { CodeMirrorRef } from "metabase/common/components/CodeMirror";
import { insertSnippet } from "metabase/querying/expressions";
import type * as Lib from "metabase-lib";

import {
  type CustomExpressionLocation,
  trackSidebarOpened,
  trackSnippetInserted,
} from "./analytics";

export type ExpressionListPanelState = {
  initialFunctionName?: Lib.DefinedClauseName;
  key: number;
};

/** Opening and using the list of expressions never applies the formula. */
export function useExpressionList(
  editorRef: RefObject<CodeMirrorRef | null>,
  location: CustomExpressionLocation,
) {
  const [panelState, setPanelState] = useState<ExpressionListPanelState | null>(
    null,
  );

  // `openFromAutocomplete` must stay the same function, because a new one resets the editor
  const isOpenRef = useRef(false);

  const open = useCallback((initialFunctionName?: Lib.DefinedClauseName) => {
    isOpenRef.current = true;
    setPanelState((panelState) => ({
      initialFunctionName,
      key: (panelState?.key ?? 0) + 1,
    }));
  }, []);

  const openFromAutocomplete = useCallback(
    (functionName?: Lib.DefinedClauseName) => {
      if (!isOpenRef.current) {
        trackSidebarOpened(location, "autocomplete");
      }
      open(functionName);
    },
    [location, open],
  );

  const close = useCallback(() => {
    isOpenRef.current = false;
    setPanelState(null);
    editorRef.current?.view?.focus();
  }, [editorRef]);

  const toggle = useCallback(() => {
    if (panelState !== null) {
      close();
    } else {
      trackSidebarOpened(location, "button");
      open();
    }
  }, [panelState, location, open, close]);

  const insert = useCallback(
    (template: string) => {
      const view = editorRef.current?.view;
      if (view === undefined) {
        return;
      }
      const { from, to } = view.state.selection.main;
      insertSnippet(view, template, from, to);
      trackSnippetInserted(location);
      view.focus();
    },
    [editorRef, location],
  );

  return { panelState, openFromAutocomplete, close, toggle, insert };
}
