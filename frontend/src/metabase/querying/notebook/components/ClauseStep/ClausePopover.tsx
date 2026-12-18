import { useDndContext } from "@dnd-kit/core";
import {
  type JSX,
  useCallback,
  useEffect,
  useLayoutEffect,
  useRef,
  useState,
} from "react";

import { Box, Popover, useStablePopoverPosition } from "metabase/ui";
import { PreventPopoverExitProvider } from "metabase/ui/components/utils/PreventPopoverExit";

import S from "./ClausePopover.module.css";

interface ClausePopoverProps {
  isInitiallyOpen?: boolean;
  disabled?: boolean;
  renderItem: (open: () => void, hasPopover?: boolean) => JSX.Element | string;
  renderPopover: (close: () => void) => JSX.Element | null;
}

const noop = () => {};

export function ClausePopover({
  isInitiallyOpen = false,
  disabled = false,
  renderItem,
  renderPopover,
}: ClausePopoverProps) {
  const [isOpen, setIsOpen] = useState(isInitiallyOpen);
  const stablePositionProps = useStablePopoverPosition("bottom-start");
  const { active } = useDndContext();

  const openerRef = useRef<Element | null>(null);
  const dropdownRef = useRef<HTMLDivElement>(null);

  const handleOpen = useCallback(() => {
    openerRef.current = document.activeElement;
    setIsOpen(true);
  }, []);

  const handleClose = useCallback(() => {
    setIsOpen(false);
  }, []);

  const handleChange = useCallback(() => {
    setIsOpen((value) => !value);
  }, []);

  useLayoutEffect(() => {
    if (active) {
      setIsOpen(false);
    }
  }, [active]);

  // Popover's returnFocus would go back to the content's own autofocused input.
  useEffect(() => {
    const opener = openerRef.current;
    if (isOpen || !(opener instanceof HTMLElement)) {
      return;
    }
    openerRef.current = null;
    const focused = document.activeElement;
    if (focused === document.body || dropdownRef.current?.contains(focused)) {
      opener.focus({ preventScroll: true });
    }
  }, [isOpen]);

  const content = renderPopover(handleClose);
  const hasPopover = content !== null && !disabled;

  return (
    <PreventPopoverExitProvider>
      <Popover
        position={stablePositionProps.position}
        middlewares={stablePositionProps.middlewares}
        onClose={stablePositionProps.onClose}
        opened={isOpen}
        offset={{ mainAxis: 4 }}
        trapFocus
        onChange={handleChange}
        classNames={{ dropdown: S.dropdown }}
        disabled={!hasPopover}
      >
        <Popover.Target>
          {renderItem(disabled ? noop : handleOpen, hasPopover)}
        </Popover.Target>
        <Popover.Dropdown ref={dropdownRef} data-testid="clause-popover">
          <Box className={S.dropdownContent} data-testid="popover-content">
            {content}
          </Box>
        </Popover.Dropdown>
      </Popover>
    </PreventPopoverExitProvider>
  );
}
