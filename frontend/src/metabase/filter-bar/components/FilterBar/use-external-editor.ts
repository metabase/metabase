import type { Editor } from "@tiptap/core";
import { useState } from "react";

import { type ExternalEditorRequest, placePillAt } from "../../editor";
import { pillToken } from "../../model";
import type { FilterBarAdapter } from "../../types";
import type { ExternalEditorView } from "../FilterPopover/types";

export const useExternalEditor = <F>(adapter: FilterBarAdapter<F>) => {
  const [request, setRequest] = useState<ExternalEditorRequest<F> | null>(null);

  const close = (editor: Editor | null) => {
    setRequest(null);
    editor?.commands.focus();
  };

  const dismiss = (editor: Editor | null) => {
    if (request) {
      close(editor);
    }
  };

  const render = (editor: Editor | null): ExternalEditorView | null =>
    request && {
      pos: request.pos,
      content: adapter.stage(request.targetStage).renderExternalEditor?.({
        ...request,
        onChange: (filter) => {
          if (editor) {
            const { pos, targetStage } = request;
            const content = adapter.stage(targetStage).toPill(filter);
            placePillAt(editor, pos, pillToken(filter, content), targetStage);
          }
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
