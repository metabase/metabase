import type { Editor } from "@tiptap/core";
import type { Transaction } from "@tiptap/pm/state";
import {
  type ReactNode,
  createContext,
  useCallback,
  useContext,
  useEffect,
  useMemo,
  useState,
} from "react";

import { Box } from "metabase/ui";

import S from "./BlockGutter.module.css";
import {
  type HoveredBlock,
  getHoveredBlock,
  isSameHoveredBlock,
} from "./utils";

interface BlockGutterContextValue {
  editor: Editor;
  block: HoveredBlock;
  /** A pinned gutter stays on its block when the pointer moves away. */
  setPinned: (isPinned: boolean) => void;
  hide: () => void;
}

const BlockGutterContext = createContext<BlockGutterContextValue | null>(null);

export function useBlockGutter(): BlockGutterContextValue {
  const value = useContext(BlockGutterContext);
  if (!value) {
    throw new Error("useBlockGutter must be used inside a BlockGutter");
  }
  return value;
}

interface BlockGutterProps {
  editor: Editor;
  container: HTMLElement | null;
  children: ReactNode;
}

/**
 * A row of actions in the left gutter of the top-level block under the
 * pointer. The children are the actions. The gutter owns the hover state, so
 * an action only reads the block from `useBlockGutter`.
 */
export function BlockGutter({ editor, container, children }: BlockGutterProps) {
  const [block, setBlock] = useState<HoveredBlock | null>(null);
  const [isPinned, setPinned] = useState(false);

  const hide = useCallback(() => {
    setBlock(null);
    setPinned(false);
  }, []);

  useEffect(() => {
    if (!container || isPinned) {
      return;
    }

    const handleMouseMove = (event: MouseEvent) => {
      // A pressed button is a text selection or a drag in progress
      if (event.buttons !== 0) {
        hide();
        return;
      }
      const hoveredBlock = getHoveredBlock(editor, container, event.clientY);
      setBlock((current) =>
        isSameHoveredBlock(current, hoveredBlock) ? current : hoveredBlock,
      );
    };

    container.addEventListener("mousemove", handleMouseMove);
    container.addEventListener("mouseleave", hide);
    // An edit can move the blocks. The next pointer move shows the gutter again.
    editor.on("update", hide);
    return () => {
      container.removeEventListener("mousemove", handleMouseMove);
      container.removeEventListener("mouseleave", hide);
      editor.off("update", hide);
    };
  }, [editor, container, isPinned, hide]);

  useEffect(() => {
    if (!isPinned) {
      return;
    }

    const handleTransaction = ({
      transaction,
    }: {
      transaction: Transaction;
    }) => {
      if (transaction.docChanged) {
        setBlock(
          (current) =>
            current && {
              ...current,
              pos: transaction.mapping.map(current.pos),
            },
        );
      }
    };

    editor.on("transaction", handleTransaction);
    return () => {
      editor.off("transaction", handleTransaction);
    };
  }, [editor, isPinned]);

  const value = useMemo(
    () => block && { editor, block, setPinned, hide },
    [editor, block, hide],
  );

  if (!value) {
    return null;
  }

  return (
    <Box
      className={S.gutter}
      style={{ top: value.block.top, left: value.block.left }}
      contentEditable={false}
      data-testid="block-gutter"
    >
      <BlockGutterContext.Provider value={value}>
        {children}
      </BlockGutterContext.Provider>
    </Box>
  );
}
