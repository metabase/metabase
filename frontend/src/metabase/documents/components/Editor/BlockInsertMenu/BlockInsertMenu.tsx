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
import { ActionIcon, Icon, Popover, TextInput, Tooltip } from "metabase/ui";
import { PreventPopoverExitProvider } from "metabase/ui/components/utils/PreventPopoverExit";
import { ALTKEY } from "metabase/utils/browser";

import { useBlockGutter } from "../BlockGutter";
import { DocumentCommandSuggestion } from "../DocumentCommandSuggestion";

const NO_QUERY_RANGE = { from: 0, to: 0 };

const TOOLTIP_OPEN_DELAY_MS = 1500;

/**
 * The "+" action of the block gutter. It opens the menu of the "/" command,
 * and puts the picked item in a new block below the block of the gutter, or
 * above it on an Alt-click.
 */
export function BlockInsertMenu() {
  const { editor, block, setPinned, hide } = useBlockGutter();
  const [isOpened, setIsOpened] = useState(false);
  const [side, setSide] = useState<BlockInsertSide>("after");
  const [query, setQuery] = useState("");
  const buttonRef = useRef<HTMLButtonElement>(null);
  const menuRef = useRef<CommandSuggestionRef>(null);

  useEffect(() => {
    setPinned(isOpened);
    return () => setPinned(false);
  }, [isOpened, setPinned]);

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
      blockPos: block.pos,
      side,
      props,
    });
    if (didInsert) {
      setIsOpened(false);
      hide();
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
  );
}
