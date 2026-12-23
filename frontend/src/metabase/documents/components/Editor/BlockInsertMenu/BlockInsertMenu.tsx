import type { Editor } from "@tiptap/core";
import type { Transaction } from "@tiptap/pm/state";
import cx from "classnames";
import {
  type KeyboardEvent,
  type MouseEvent as ReactMouseEvent,
  useEffect,
  useRef,
  useState,
} from "react";
import { t } from "ttag";

import {
  type BlockInsertSide,
  type CommandProps,
  runCommandInNewBlock,
} from "metabase/rich_text_editing/tiptap/extensions/Command/CommandExtension";
import type { CommandSuggestionRef } from "metabase/rich_text_editing/tiptap/extensions/Command/CommandSuggestion";
import {
  ActionIcon,
  Box,
  Icon,
  Popover,
  TextInput,
  Tooltip,
} from "metabase/ui";
import { PreventPopoverExitProvider } from "metabase/ui/components/utils/PreventPopoverExit";
import { ALTKEY } from "metabase/utils/browser";

import { ANCHOR_LINK_PINNED_ATTRIBUTE } from "../AnchorLinkMenu/AnchorLinkMenu";
import { DocumentCommandSuggestion } from "../DocumentCommandSuggestion";

import S from "./BlockInsertMenu.module.css";
import {
  type HoveredBlock,
  getAnchorLinkMenu,
  getHoveredBlock,
  isInAnchorLinkMenu,
  isSameHoveredBlock,
} from "./utils";

// The menu has no "/" query in the document
const NO_QUERY_RANGE = { from: 0, to: 0 };

const TOOLTIP_OPEN_DELAY_MS = 1500;

interface BlockInsertMenuProps {
  editor: Editor;
  /** The element that contains the editor content and the gutter to its left */
  container: HTMLElement | null;
}

/**
 * A "+" button in the left gutter of the top-level block under the pointer.
 * It opens the menu of the "/" command, and puts the picked item in a new
 * block below the hovered block, or above it on an Alt-click.
 */
export function BlockInsertMenu({ editor, container }: BlockInsertMenuProps) {
  const [hoveredBlock, setHoveredBlock] = useState<HoveredBlock | null>(null);
  const [isOpened, setIsOpened] = useState(false);
  const [side, setSide] = useState<BlockInsertSide>("after");
  const [query, setQuery] = useState("");
  const buttonRef = useRef<HTMLButtonElement>(null);
  const menuRef = useRef<CommandSuggestionRef>(null);

  useEffect(() => {
    if (!container || isOpened) {
      return;
    }

    const hide = () => setHoveredBlock(null);
    // The "Copy link" button of a heading is not in the container
    const handleMouseLeave = (event: MouseEvent) => {
      if (!isInAnchorLinkMenu(event.relatedTarget)) {
        hide();
      }
    };
    const handleMouseMove = (event: MouseEvent) => {
      // A pressed button is a text selection or a drag in progress
      if (event.buttons !== 0) {
        hide();
        return;
      }
      const block = getHoveredBlock(editor, container, event.clientY);
      setHoveredBlock((current) =>
        isSameHoveredBlock(current, block) ? current : block,
      );
    };

    container.addEventListener("mousemove", handleMouseMove);
    container.addEventListener("mouseleave", handleMouseLeave);
    // An edit can move the blocks. The next pointer move shows the button again.
    editor.on("update", hide);
    return () => {
      container.removeEventListener("mousemove", handleMouseMove);
      container.removeEventListener("mouseleave", handleMouseLeave);
      editor.off("update", hide);
    };
  }, [editor, container, isOpened]);

  useEffect(() => {
    if (!isOpened) {
      return;
    }

    const handleTransaction = ({
      transaction,
    }: {
      transaction: Transaction;
    }) => {
      if (transaction.docChanged) {
        setHoveredBlock(
          (block) =>
            block && { ...block, pos: transaction.mapping.map(block.pos) },
        );
      }
    };

    editor.on("transaction", handleTransaction);
    return () => {
      editor.off("transaction", handleTransaction);
    };
  }, [editor, isOpened]);

  // The "Copy link" button of a heading shows only while the pointer is on
  // the heading. It must also show while the pointer is on the "+" button,
  // and the "+" button must stay while the pointer is on it.
  const headingPos = hoveredBlock?.isHeading ? hoveredBlock.pos : null;
  useEffect(() => {
    const anchorLinkMenu =
      headingPos === null ? null : getAnchorLinkMenu(editor, headingPos);
    if (!anchorLinkMenu) {
      return;
    }

    const handleMouseLeave = (event: MouseEvent) => {
      const isBackInContainer =
        event.relatedTarget instanceof Node &&
        container?.contains(event.relatedTarget);
      if (!isBackInContainer && !isOpened) {
        setHoveredBlock(null);
      }
    };

    anchorLinkMenu.setAttribute(ANCHOR_LINK_PINNED_ATTRIBUTE, "");
    anchorLinkMenu.addEventListener("mouseleave", handleMouseLeave);
    return () => {
      anchorLinkMenu.removeAttribute(ANCHOR_LINK_PINNED_ATTRIBUTE);
      anchorLinkMenu.removeEventListener("mouseleave", handleMouseLeave);
    };
  }, [editor, container, headingPos, isOpened]);

  if (!hoveredBlock) {
    return null;
  }

  const handleButtonClick = (event: ReactMouseEvent<HTMLButtonElement>) => {
    setSide(event.altKey ? "before" : "after");
    setQuery("");
    setIsOpened((wasOpened) => !wasOpened);
  };

  const handleCommand = (props: CommandProps) => {
    if (props.clearQuery) {
      setQuery("");
      return;
    }

    const didInsert = runCommandInNewBlock({
      editor,
      blockPos: hoveredBlock.pos,
      side,
      props,
    });
    if (didInsert) {
      setIsOpened(false);
      setHoveredBlock(null);
    }
  };

  const handleKeyDown = (event: KeyboardEvent<HTMLInputElement>) => {
    if (event.key === "Escape") {
      event.preventDefault();
      event.stopPropagation();
      setIsOpened(false);
      buttonRef.current?.focus();
      return;
    }
    if (menuRef.current?.onKeyDown({ event: event.nativeEvent })) {
      event.preventDefault();
    }
  };

  return (
    <Box
      className={cx(S.gutter, { [S.heading]: hoveredBlock.isHeading })}
      style={{ top: hoveredBlock.top, left: hoveredBlock.left }}
      contentEditable={false}
      data-testid="block-insert-gutter"
    >
      <PreventPopoverExitProvider>
        <Popover
          opened={isOpened}
          onChange={setIsOpened}
          position="bottom-start"
          trapFocus
        >
          <Popover.Target>
            <Tooltip
              disabled={isOpened}
              openDelay={TOOLTIP_OPEN_DELAY_MS}
              label={t`${ALTKEY}-click to add a block above`}
            >
              <ActionIcon
                ref={buttonRef}
                aria-label={t`Add a block`}
                aria-haspopup="dialog"
                aria-expanded={isOpened}
                variant="subtle"
                size="sm"
                onClick={handleButtonClick}
              >
                <Icon name="add" />
              </ActionIcon>
            </Tooltip>
          </Popover.Target>
          <Popover.Dropdown
            w={320}
            p="0.75rem"
            aria-label={t`Add a block`}
            data-testid="block-insert-menu"
          >
            <TextInput
              value={query}
              onChange={(event) => setQuery(event.target.value)}
              onKeyDown={handleKeyDown}
              placeholder={t`Search…`}
              aria-label={t`Search blocks`}
              leftSection={<Icon name="search" />}
              mb="sm"
              data-autofocus
            />
            <DocumentCommandSuggestion
              ref={menuRef}
              items={[]}
              query={query}
              editor={editor}
              range={NO_QUERY_RANGE}
              command={handleCommand}
              insertsNewBlock
            />
          </Popover.Dropdown>
        </Popover>
      </PreventPopoverExitProvider>
    </Box>
  );
}
