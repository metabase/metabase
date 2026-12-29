import type { Editor } from "@tiptap/core";
import { Fragment, createElement, useCallback, useRef, useState } from "react";
import { useLatest } from "react-use";

import {
  type ExternalEditorRequest,
  getExternalEditorRange,
  getTreeIndexAt,
  placePill,
  previewExternalEditorChange,
  setExternalEditorTarget,
} from "../../editor";
import { pillToken } from "../../model";
import type { FilterBarAdapter } from "../../types";
import type { ExternalEditorView } from "../FilterPopover/types";

export const useExternalEditor = <F>(adapter: FilterBarAdapter<F>) => {
  const [session, setSession] = useState<ExternalEditorRequest<F> | null>(null);
  const sessionRef = useRef<ExternalEditorRequest<F> | null>(null);
  const [sessionCount, setSessionCount] = useState(0);
  const adapterRef = useLatest(adapter);
  // true while the host asks about another draft, which takes the focus from the Bar
  const isOpeningRef = useRef(false);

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
      const startSession = () => {
        isOpeningRef.current = false;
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
      };

      const { inlineEditor } = adapterRef.current;
      const editorKeys = [sessionRef.current?.editor, request.editor];
      if (inlineEditor && editorKeys.includes(inlineEditor.editor)) {
        isOpeningRef.current = true;
        inlineEditor.beforeOpen(startSession);
      } else {
        startSession();
      }
    },
    [adapterRef],
  );

  const isInline =
    session !== null && session.editor === adapter.inlineEditor?.editor;

  const render = (editor: Editor): ExternalEditorView | null => {
    if (!session) {
      return null;
    }
    const { targetTree, ...request } = session;
    const treeAdapter = adapter.tree(targetTree);
    const onClose = () => close(editor, { refocus: !isInline });
    const toToken = (filter: F) =>
      pillToken(filter, treeAdapter.toPill(filter));
    const content = treeAdapter.renderExternalEditor?.({
      ...request,
      previewChange: (filter) =>
        previewExternalEditorChange(editor.state, toToken(filter), targetTree),
      onChange: (filter) => {
        const range = getExternalEditorRange(editor.state);
        if (range) {
          placePill(editor, range, toToken(filter), targetTree);
        }
        onClose();
      },
      onClose,
    });

    return { content: createElement(Fragment, { key: sessionCount }, content) };
  };

  return {
    isOpen: session !== null,
    isInline,
    isOpeningRef,
    open,
    close,
    render,
  };
};
