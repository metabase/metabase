import type { Editor } from "@tiptap/core";
import { Fragment, createElement, useCallback, useRef, useState } from "react";

import {
  type ExternalEditorRequest,
  editPill,
  getExternalEditorRange,
  getExternalEditorTarget,
  getTreeIndexAt,
  placePill,
  previewExternalEditorChange,
  setExternalEditorTarget,
} from "../../editor";
import { pillToken } from "../../model";
import type { ExternalEditorExitGuard, FilterBarAdapter } from "../../types";
import type { ExternalEditorView } from "../FilterPopover/types";

type ExternalEditorSession<F> = ExternalEditorRequest<F> & { key: number };

/** One external editor at a time. Others open, and the Bar changes, only once it exits. */
export const useExternalEditor = <F>(adapter: FilterBarAdapter<F>) => {
  const [session, setSession] = useState<ExternalEditorSession<F> | null>(null);
  // event handlers read the open session before React renders again
  const sessionRef = useRef<ExternalEditorSession<F> | null>(null);
  const sessionCountRef = useRef(0);
  const exitGuardRef = useRef<ExternalEditorExitGuard | null>(null);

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

  const runAfterExit = useCallback(
    (
      editor: Editor,
      action: () => void,
      { ask = true }: { ask?: boolean } = {},
    ) => {
      if (!sessionRef.current) {
        action();
        return;
      }
      const exit = () => {
        close(editor, { refocus: false });
        action();
      };
      const guard = exitGuardRef.current;
      if (guard) {
        guard(exit, { ask });
      } else {
        exit();
      }
    },
    [close],
  );

  const open = useCallback(
    (editor: Editor, request: ExternalEditorRequest<F>) =>
      runAfterExit(editor, () => {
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
      }),
    [runAfterExit],
  );

  const returnToColumnList = (editor: Editor) => {
    const target = getExternalEditorTarget(editor.state);
    const range = getExternalEditorRange(editor.state);
    close(editor, { refocus: false });
    editor.view.focus();
    if (target && range) {
      if (target.filter === undefined) {
        editor.commands.setTextSelection(range.from);
      } else {
        editPill(editor, range.from, "column");
      }
    }
  };

  const render = (editor: Editor): ExternalEditorView | null => {
    if (!session) {
      return null;
    }
    const { key, isFromColumnList, targetTree, ...request } = session;
    const treeAdapter = adapter.tree(targetTree);
    const toToken = (filter: F) =>
      pillToken(filter, treeAdapter.toPill(filter));
    const content = treeAdapter.renderExternalEditor?.({
      ...request,
      previewChange: (filter) =>
        previewExternalEditorChange(editor.state, toToken(filter), targetTree),
      onChange: (filter) => {
        // a filter whose pill or position is gone is never written somewhere else
        const range = getExternalEditorRange(editor.state);
        if (range) {
          placePill(editor, range, toToken(filter), targetTree);
        }
        close(editor);
      },
      onClose: (options) => close(editor, options),
      onBack: isFromColumnList ? () => returnToColumnList(editor) : undefined,
      exitGuard: exitGuardRef,
    });
    return {
      // a new key starts a new editor, so a draft never moves to another pill
      content: createElement(Fragment, { key }, content),
      isDetached: adapter.detachedEditors?.includes(request.editor) ?? false,
    };
  };

  return {
    isOpen: session !== null,
    open,
    close,
    runAfterExit,
    render,
  };
};
