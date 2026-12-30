import type { Editor } from "@tiptap/core";
import { useState } from "react";

import {
  type ExternalEditorRequest,
  getDocumentTreeFilters,
  getExternalEditorRange,
  placePill,
} from "../../editor";
import { pillToken } from "../../model";
import type { FilterBarAdapter } from "../../types";
import type { ExternalEditorView } from "../FilterPopover/types";

export const useExternalEditor = <F>(adapter: FilterBarAdapter<F>) => {
  const [request, setRequest] = useState<ExternalEditorRequest<F> | null>(null);

  /** Returns whether there was an external editor to close */
  const close = (editor: Editor, { refocus = true } = {}) => {
    if (!request) {
      return false;
    }
    setRequest(null);
    if (refocus) {
      editor.commands.focus();
    }
    return true;
  };

  const render = (editor: Editor): ExternalEditorView | null => {
    if (!request) {
      return null;
    }
    const { targetTree } = request;
    const range = getExternalEditorRange(editor, request);
    const treeAdapter = adapter.tree(targetTree);
    const isLocked =
      request.filter !== undefined &&
      (treeAdapter.isLocked?.(
        request.filter,
        getDocumentTreeFilters<F>(editor.state.doc, targetTree),
      ) ??
        false);
    return {
      range,
      content: treeAdapter.renderExternalEditor?.({
        ...request,
        isLocked,
        onChange: (filter) => {
          const content = treeAdapter.toPill(filter);
          if (
            placePill(editor, range, pillToken(filter, content), targetTree)
          ) {
            close(editor);
          }
        },
        onClose: () => close(editor),
      }),
    };
  };

  return {
    isOpen: request !== null,
    open: setRequest,
    close,
    render,
  };
};
