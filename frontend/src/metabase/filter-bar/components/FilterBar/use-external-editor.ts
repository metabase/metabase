import type { Editor } from "@tiptap/core";
import { useState } from "react";

import { type ExternalEditorRequest, placePillAt } from "../../editor";
import { pillToken } from "../../model";
import type { FilterBarAdapter } from "../../types";
import type { ExternalEditorView } from "../FilterPopover/types";

export const useExternalEditor = <F>(adapter: FilterBarAdapter<F>) => {
  const [request, setRequest] = useState<ExternalEditorRequest<F> | null>(null);

  const close = (editor: Editor) => {
    setRequest(null);
    editor.commands.focus();
  };

  const dismiss = (editor: Editor) => {
    if (request) {
      close(editor);
    }
  };

  const render = (editor: Editor): ExternalEditorView | null =>
    request && {
      pos: request.pos,
      content: adapter.tree(request.targetTree).renderExternalEditor?.({
        ...request,
        onChange: (filter) => {
          const { pos, targetTree } = request;
          const content = adapter.tree(targetTree).toPill(filter);
          placePillAt(editor, pos, pillToken(filter, content), targetTree);
          close(editor);
        },
        onClose: () => close(editor),
      }),
    };

  return {
    open: setRequest,
    dismiss,
    render,
  };
};
