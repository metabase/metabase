import type { NodeViewProps } from "@tiptap/react";
import type { MouseEvent } from "react";

import { handleNodeClick } from "../../editor";

export const useNodeClick = ({
  editor,
  node,
  getPos,
}: Pick<NodeViewProps, "editor" | "node" | "getPos">) => {
  return {
    // Focusing the bar on press would open the suggestions at the stale caret.
    onMouseDown: (event: MouseEvent) => event.preventDefault(),
    onClick: (event: MouseEvent) => {
      const pos = getPos();
      if (pos !== undefined) {
        handleNodeClick(editor, node, pos, event.nativeEvent);
      }
    },
  };
};
