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

export const useExternalEditor = <F>(adapter: FilterBarAdapter<F>) => {
  const [session, setSession] = useState<ExternalEditorRequest<F> | null>(null);
  const sessionRef = useRef<ExternalEditorRequest<F> | null>(null);
  const [sessionCount, setSessionCount] = useState(0);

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
      sessionRef.current = request;
      setSession(request);
      setSessionCount((count) => count + 1);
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
    const { targetTree, ...request } = session;
    const treeAdapter = adapter.tree(targetTree);
    const content = treeAdapter.renderExternalEditor?.({
      ...request,
      onChange: (filter) => {
        const range = getExternalEditorRange(editor.state);
        if (range) {
          const token = pillToken(filter, treeAdapter.toPill(filter));
          placePill(editor, range, token, targetTree);
        }
        close(editor);
      },
      onClose: () => close(editor),
    });

    return { content: createElement(Fragment, { key: sessionCount }, content) };
  };

  return {
    isOpen: session !== null,
    open,
    close,
    render,
  };
};
