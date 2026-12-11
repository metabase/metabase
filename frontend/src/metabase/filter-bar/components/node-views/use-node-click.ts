import type { NodeViewProps } from "@tiptap/react";
import type { MouseEvent } from "react";

import { useFilterBarContext } from "../FilterBar/FilterBarContext";

export const useNodeClick = ({
  editor,
  node,
  getPos,
}: Pick<NodeViewProps, "editor" | "node" | "getPos">) => {
  const { onNodeClick } = useFilterBarContext();
  return {
    // Focusing the bar on press would open the suggestions at the stale caret.
    onMouseDown: (event: MouseEvent) => event.preventDefault(),
    onClick: (event: MouseEvent) => {
      const pos = getPos();
      if (pos !== undefined) {
        onNodeClick(editor, node, pos, event.nativeEvent);
      }
    },
  };
};
