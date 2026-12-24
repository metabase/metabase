import type { Editor } from "@tiptap/core";
import { Fragment, createElement, useCallback, useRef, useState } from "react";

import {
  type ExternalEditorRequest,
  getExternalEditorRange,
  getTreeIndexAt,
  placePill,
  setExternalEditorTarget,
} from "../../editor";
import { pillToken } from "../../model";
import type { FilterBarAdapter } from "../../types";
import type { ExternalEditorView } from "../FilterPopover/types";

type ExternalEditorSession<F> = ExternalEditorRequest<F> & { key: number };

export const useExternalEditor = <F>(adapter: FilterBarAdapter<F>) => {
  const [session, setSession] = useState<ExternalEditorSession<F> | null>(null);
  // event handlers read the open session before React renders again
  const sessionRef = useRef<ExternalEditorSession<F> | null>(null);
  const sessionCountRef = useRef(0);

  /** Returns whether there was an external editor to close */
  const close = useCallback((editor: Editor, { refocus = true } = {}) => {
    if (!sessionRef.current) {
      return false;
    }
    sessionRef.current = null;
    setSession(null);
    if (!editor.isDestroyed) {
      editor.view.dispatch(setExternalEditorTarget(editor.state.tr, null));
      if (refocus) {
        editor.commands.focus();
      }
    }
    return true;
  }, []);

  const open = useCallback(
    (editor: Editor, request: ExternalEditorRequest<F>) => {
      const nextSession = { ...request, key: ++sessionCountRef.current };
      sessionRef.current = nextSession;
      setSession(nextSession);
      editor.view.dispatch(
        setExternalEditorTarget(editor.state.tr, {
          pos: request.pos,
          filter: request.filter,
          treeIndex: getTreeIndexAt(editor.state.doc, request.pos),
          isLost: false,
        }),
      );
    },
    [],
  );

  const render = (editor: Editor): ExternalEditorView | null => {
    if (!session) {
      return null;
    }
    const { key, targetTree, ...request } = session;
    const treeAdapter = adapter.tree(targetTree);
    const content = treeAdapter.renderExternalEditor?.({
      ...request,
      onChange: (filter) => {
        // a filter whose pill or position is gone is never written somewhere else
        const range = getExternalEditorRange(editor.state);
        if (range) {
          const token = pillToken(filter, treeAdapter.toPill(filter));
          placePill(editor, range, token, targetTree);
        }
        close(editor);
      },
      onClose: () => close(editor),
    });
    // a new key starts a new editor, so a draft never moves to another pill
    return { content: createElement(Fragment, { key }, content) };
  };

  return {
    isOpen: session !== null,
    open,
    close,
    render,
  };
};
