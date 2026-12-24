import type { NodeViewProps } from "@tiptap/react";
import type { MouseEvent } from "react";

import {
  getContext,
  getExternalEditorRange,
  getExternalEditorTarget,
  handleNodeClick,
} from "../../editor";

export const useNodeClick = ({
  editor,
  getPos,
}: Pick<NodeViewProps, "editor" | "getPos">) => {
  return {
    // Focusing the bar on press would open the suggestions at the stale caret.
    onMouseDown: (event: MouseEvent) => event.preventDefault(),
    onClick: (event: MouseEvent) => {
      const { nativeEvent } = event;
      const isEditedPill =
        getExternalEditorTarget(editor.state)?.filter !== undefined &&
        getExternalEditorRange(editor.state)?.from === getPos();
      getContext(editor).runAfterExternalEditorExit(editor, () => {
        const pos = getPos();
        const node = pos !== undefined ? editor.state.doc.nodeAt(pos) : null;
        if (isEditedPill) {
          editor.commands.focus();
        } else if (pos !== undefined && node) {
          handleNodeClick(editor, node, pos, nativeEvent);
        }
      });
    },
  };
};
