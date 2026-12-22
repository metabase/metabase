import type { Editor } from "@tiptap/core";
import { useState } from "react";

import {
  type ExternalEditorRequest,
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

  const render = (editor: Editor): ExternalEditorView | null =>
    request && {
      range: getExternalEditorRange(editor, request),
      content: adapter.tree(request.targetTree).renderExternalEditor?.({
        ...request,
        onChange: (filter) => {
          const { targetTree } = request;
          const content = adapter.tree(targetTree).toPill(filter);
          placePill(
            editor,
            getExternalEditorRange(editor, request),
            pillToken(filter, content),
            targetTree,
          );
          close(editor);
        },
        onClose: () => close(editor),
      }),
    };

  return {
    isOpen: request !== null,
    open: setRequest,
    close,
    render,
  };
};
