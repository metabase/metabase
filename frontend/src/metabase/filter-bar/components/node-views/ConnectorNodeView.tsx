import { type NodeViewProps, NodeViewWrapper } from "@tiptap/react";
import { match } from "ts-pattern";

import { Flex, Icon } from "metabase/ui";

import {
  getConnectorToken,
  getContext,
  hasErrorDecoration,
  hasSelectionDecoration,
} from "../../editor";
import { PAREN_TEXT } from "../../model";

import S from "./ConnectorNodeView.module.css";

export const ConnectorNodeView = ({
  editor,
  node,
  decorations,
  deleteNode,
}: NodeViewProps) => {
  const token = getConnectorToken(node);
  if (!token) {
    return null;
  }
  const { type } = token;
  return (
    <NodeViewWrapper as="span">
      <Flex
        className={S.connector}
        component="span"
        pos="relative"
        align="center"
        justify="center"
        ff="monospace"
        fw={500}
        lh={1.15}
        tt="uppercase"
        data-paren={type in PAREN_TEXT || undefined}
        data-selected={hasSelectionDecoration(decorations) || undefined}
        data-error={hasErrorDecoration(decorations) || undefined}
        onMouseDown={(event) => event.preventDefault()}
        onClick={() =>
          getContext(editor).runAfterExternalEditorExit(editor, () => {
            deleteNode();
            editor.commands.focus();
          })
        }
      >
        <span className={S.label}>
          {match(type)
            .with("and", () => "and")
            .with("or", () => "or")
            .with("open", "close", (paren) => PAREN_TEXT[paren])
            .exhaustive()}
        </span>
        <span className={S.removeIcon}>
          <Icon name="close" size={12} />
        </span>
      </Flex>
    </NodeViewWrapper>
  );
};
