import {
  NodeViewContent,
  type NodeViewProps,
  NodeViewWrapper,
} from "@tiptap/react";
import { P, match } from "ts-pattern";

import { FixedSizeIcon, Flex } from "metabase/ui";

import {
  getContext,
  getNodeViewTreeIndex,
  getPillToken,
  hasErrorDecoration,
  hasExternalEditorTargetDecoration,
  hasSelectionDecoration,
  isDraftNode,
  isTextDraft,
} from "../../editor";
import { isOpaquePillContent, isPartsPillContent } from "../../types";
import { PartView } from "../pill/PartView/PartView";
import PartsS from "../pill/PartsCommon.module.css";
import { PillFrame } from "../pill/PillFrame/PillFrame";
import { PillPart } from "../pill/PillPart/PillPart";

import { useNodeClick } from "./use-node-click";

export const PillNodeView = (props: NodeViewProps) => {
  const { editor, node, decorations, deleteNode } = props;
  const nodeClick = useNodeClick(props);
  const handleRemove = () =>
    getContext(editor).runAfterExternalEditorExit(editor, () => {
      deleteNode();
      editor.commands.focus();
    });

  if (isDraftNode(node)) {
    const isText = isTextDraft(node);
    return (
      <NodeViewWrapper as="span">
        <PillFrame isEditing isText={isText} onRemove={handleRemove}>
          <NodeViewContent<"span">
            as="span"
            className={PartsS.parts}
            data-text={isText || undefined}
          />
        </PillFrame>
      </NodeViewWrapper>
    );
  }

  const token = getPillToken(node);
  if (!token) {
    return null;
  }

  const { content } = token;
  const isOpaque = isOpaquePillContent(content);

  return (
    <NodeViewWrapper as="span" {...nodeClick}>
      <PillFrame
        isSelected={
          hasSelectionDecoration(decorations) ||
          hasExternalEditorTargetDecoration(decorations)
        }
        hasError={hasErrorDecoration(decorations)}
        isOpaqueContent={isOpaque}
        onRemove={handleRemove}
      >
        <Flex
          className={PartsS.parts}
          component="span"
          align="center"
          gap={isOpaque ? "xxxs" : 0}
        >
          {match(content)
            .with(P.when(isOpaquePillContent), ({ displayName, icon }) => (
              <>
                <FixedSizeIcon className={PartsS.icon} name={icon} size={10} />
                <PillPart variant="value">{displayName}</PillPart>
              </>
            ))
            .with(P.when(isPartsPillContent), ({ parts }) => {
              const targetTree = getNodeViewTreeIndex(props);
              return (
                <>
                  <PartView
                    part={{ type: "column", column: parts.column, targetTree }}
                  />
                  <PartView
                    part={{ type: "operator", operator: parts.operator }}
                  />
                  <PartView part={{ type: "values", parts, targetTree }} />
                </>
              );
            })
            .exhaustive()}
        </Flex>
      </PillFrame>
    </NodeViewWrapper>
  );
};
