/* eslint-disable @typescript-eslint/no-unsafe-assignment, @typescript-eslint/no-unsafe-member-access -- FIXME: any-typed values */
import type { NodeViewProps } from "@tiptap/core";
import {
  BulletList,
  type BulletListOptions,
} from "@tiptap/extension-bullet-list";
import { NodeViewContent, ReactNodeViewRenderer } from "@tiptap/react";

import { createIdAttribute, createProseMirrorPlugin } from "../NodeIds";
import { type BlockNodeOptions, DefaultBlockShell } from "../shared/BlockShell";
import { createJoinAdjacentListsPlugin } from "../shared/join-adjacent-lists";

export const CustomBulletList = BulletList.extend<
  BulletListOptions & BlockNodeOptions
>({
  addAttributes() {
    return {
      ...createIdAttribute(),
    };
  },

  addNodeView() {
    return ReactNodeViewRenderer(BulletListNodeView);
  },

  addProseMirrorPlugins() {
    return [
      createProseMirrorPlugin(BulletList.name),
      createJoinAdjacentListsPlugin(BulletList.name),
    ];
  },
});

export const BulletListNodeView = ({
  node,
  editor,
  getPos,
  extension,
}: NodeViewProps) => {
  const BlockShell = extension.options.blockShell ?? DefaultBlockShell;

  return (
    <BlockShell
      node={node}
      editor={editor}
      getPos={getPos}
      hideMenus={extension.options.editorContext === "comments"}
    >
      <NodeViewContent<"ul"> as="ul" />
    </BlockShell>
  );
};
