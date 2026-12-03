/* eslint-disable @typescript-eslint/no-unsafe-assignment, @typescript-eslint/no-unsafe-return -- FIXME: any-typed values */
import { Node, type NodeViewProps, mergeAttributes } from "@tiptap/core";
import type { Node as ProseMirrorNode } from "@tiptap/pm/model";
import { Plugin, PluginKey } from "@tiptap/pm/state";
import {
  NodeViewContent,
  NodeViewWrapper,
  ReactNodeViewRenderer,
} from "@tiptap/react";
import type React from "react";
import { useRef, useState } from "react";

import { Box, Flex } from "metabase/ui";

import S from "./ResizeNode.module.css";

export const RESIZE_NODE_MIN_HEIGHT = 280;
export const RESIZE_NODE_DEFAULT_HEIGHT = 442;

export const ResizeNode: Node<{
  HTMLAttributes: {
    height: number;
    minHeight: number;
  };
}> = Node.create({
  name: "resizeNode",
  group: "block",
  content: "(flexContainer|cardEmbed)",
  draggable: false,
  selectable: false,
  isolating: true,
  disableDropCursor: true,

  addAttributes() {
    return {
      height: {
        default: RESIZE_NODE_DEFAULT_HEIGHT,
        parseHTML: (element) => {
          const rawValue = element.getAttribute("data-height");
          return (rawValue && parseInt(rawValue, 10)) || null;
        },
      },
      minHeight: {
        default: RESIZE_NODE_MIN_HEIGHT,
        parseHTML: (element) => {
          const rawValue = element.getAttribute("data-min-height");
          return (rawValue && parseInt(rawValue, 10)) || null;
        },
      },
    };
  },

  parseHTML() {
    return [
      {
        tag: `div[data-type="${ResizeNode.name}"]`,
      },
    ];
  },

  renderHTML({ node, HTMLAttributes }) {
    return [
      "div",
      mergeAttributes(
        HTMLAttributes,
        {
          "data-type": ResizeNode.name,
          "data-height": node.attrs.height,
          "data-min-height": node.attrs.minHeight,
        },
        this.options.HTMLAttributes,
      ),
      0,
    ];
  },
  addNodeView() {
    return ReactNodeViewRenderer(ResizeNodeView);
  },

  addProseMirrorPlugins() {
    return [
      new Plugin({
        key: new PluginKey("removeEmptyResizeNodes"),
        appendTransaction: (transactions, _oldState, newState) => {
          if (!transactions.some((tr) => tr.docChanged)) {
            return null;
          }
          const emptyResizeNodes: { pos: number; nodeSize: number }[] = [];
          newState.doc.descendants((node, pos) => {
            if (node.type.name !== ResizeNode.name) {
              return !node.isTextblock;
            }
            if (isEmptyResizeNode(node)) {
              emptyResizeNodes.push({ pos, nodeSize: node.nodeSize });
            }
            return false;
          });
          if (emptyResizeNodes.length === 0) {
            return null;
          }
          const tr = newState.tr;
          emptyResizeNodes.reverse().forEach(({ pos, nodeSize }) => {
            tr.delete(pos, pos + nodeSize);
          });
          return tr;
        },
      }),
    ];
  },
});

const isEmptyResizeNode = (node: ProseMirrorNode) => {
  const flexContainer = node.firstChild;
  const supportingText = flexContainer?.firstChild;
  return (
    flexContainer?.type.name === "flexContainer" &&
    flexContainer.childCount === 1 &&
    supportingText?.type.name === "supportingText" &&
    supportingText.childCount === 1 &&
    supportingText.firstChild?.content.size === 0
  );
};

const ResizeNodeView = ({
  node: { attrs },
  updateAttributes,
}: NodeViewProps) => {
  const { minHeight } = attrs;

  const [height, setHeight] = useState(attrs.height);
  const _height = useRef(attrs.height);

  const computeHeight = (delta: number) => {
    const newHeight = _height.current + delta;

    return newHeight < minHeight ? minHeight : newHeight;
  };

  const handleDrag = (delta: number) => {
    setHeight(computeHeight(delta));
  };

  const handleDragEnd = (delta: number) => {
    const newHeight = computeHeight(delta);
    setHeight(newHeight);
    updateAttributes({
      height: newHeight,
    });
    _height.current = newHeight;
  };

  return (
    <NodeViewWrapper
      style={{ height }}
      className={S.wrapper}
      data-type="resizeNode"
    >
      <NodeViewContent className={S.content} />
      <DragHandle onDrag={handleDrag} onDragEnd={handleDragEnd} />
    </NodeViewWrapper>
  );
};

const DragHandle = ({
  onDrag,
  onDragEnd,
}: {
  onDrag: (val: number) => void;
  onDragEnd: (val: number) => void;
}) => {
  const startY = useRef<number | null>(null);

  const handleMouseDown = (e: React.MouseEvent) => {
    startY.current = e.pageY;

    const handleMouseMove = (e: MouseEvent) => {
      if (startY.current) {
        const delta = e.pageY - startY.current;
        onDrag?.(delta);
      }
    };

    window.addEventListener("mousemove", handleMouseMove);
    window.addEventListener(
      "mouseup",
      (e) => {
        window.removeEventListener("mousemove", handleMouseMove);
        if (startY.current) {
          onDragEnd?.(e.pageY - startY.current);
          startY.current = null;
        }
      },
      {
        once: true,
      },
    );
  };

  return (
    <Flex justify="center" className={S.dragContainer} contentEditable={false}>
      <Box
        className={S.dragHandle}
        onMouseDown={handleMouseDown}
        data-testid="resize-node-drag-handle"
      />
    </Flex>
  );
};
