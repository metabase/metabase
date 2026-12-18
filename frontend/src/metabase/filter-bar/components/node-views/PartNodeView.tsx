import { type NodeViewProps, NodeViewWrapper } from "@tiptap/react";

import { getDraftPart } from "../../editor";
import { PartView } from "../pill/PartView/PartView";

import { useNodeClick } from "./use-node-click";

export const PartNodeView = ({ editor, node, getPos }: NodeViewProps) => {
  const part = getDraftPart(node);
  const nodeClick = useNodeClick({ editor, node, getPos });

  if (!part) {
    return null;
  }

  return (
    <NodeViewWrapper as="span" {...nodeClick}>
      <PartView part={part} isEditing />
    </NodeViewWrapper>
  );
};
