import type { Editor } from "@tiptap/core";
import { useState } from "react";

import {
  type ExternalEditorRequest,
  getPillRectAt,
  placePillAt,
} from "../../editor";
import { pillToken } from "../../model";
import type { FilterBarAdapter } from "../../types";

export const useExternalEditor = <F>(adapter: FilterBarAdapter<F>) => {
  const [request, setRequest] = useState<ExternalEditorRequest<F> | null>(null);

  const close = (editor: Editor | null) => {
    setRequest(null);
    editor?.commands.focus();
  };

  const getRect = (editor: Editor | null) =>
    editor && request ? getPillRectAt(editor, request.pos) : null;

  const dismiss = (editor: Editor | null) => {
    if (request) {
      close(editor);
    }
  };

  const render = (editor: Editor | null) =>
    request &&
    adapter.tree(request.targetTree).renderExternalEditor?.({
      ...request,
      onChange: (filter) => {
        if (editor) {
          const { pos, targetTree } = request;
          const content = adapter.tree(targetTree).toPill(filter);
          placePillAt(editor, pos, pillToken(filter, content), targetTree);
        }
        close(editor);
      },
      onClose: () => close(editor),
    });

  return {
    open: setRequest,
    getRect,
    dismiss,
    render,
  };
};
