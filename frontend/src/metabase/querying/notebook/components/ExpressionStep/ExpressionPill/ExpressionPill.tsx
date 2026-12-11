import { useMergedRef } from "@mantine/hooks";
import cx from "classnames";
import {
  type KeyboardEvent,
  type MouseEvent,
  type Ref,
  forwardRef,
  useId,
  useRef,
  useState,
} from "react";
import { t } from "ttag";

import { useClickOrDoubleClick } from "metabase/querying/common/hooks/use-click-or-double-click";
import {
  Box,
  Ellipsified,
  Flex,
  Icon,
  Tooltip,
  UnstyledButton,
} from "metabase/ui";

import { ExpressionNameInput } from "../ExpressionNameInput";
import { PILL_HEIGHT, PILL_MARGIN } from "../constants";
import { useFocusAfterClose } from "../use-focus-after-close";

import S from "./ExpressionPill.module.css";
import { getPillDescription } from "./utils";

export type ExpressionPillRename = {
  /** The untranslated name. The pill can show a translated one. */
  name: string;
  /** Return false to keep the name field closed. */
  onStart: () => boolean;
  onRename: (name: string) => void;
};

type ExpressionPillProps = {
  name: string;
  isPlaceholder?: boolean;
  isSelected?: boolean;
  hasUnappliedChanges?: boolean;
  readOnly?: boolean;
  rename?: ExpressionPillRename;
  onOpen?: () => void;
  onRemove?: () => void;
};

/**
 * Removing the column drops a name that is still being typed, so that the field can't
 * rename the column after it is gone, or another column that takes its place.
 */
export const ExpressionPill = forwardRef(function ExpressionPill(
  {
    name,
    isPlaceholder = false,
    isSelected = false,
    hasUnappliedChanges = false,
    readOnly = false,
    rename,
    onOpen,
    onRemove,
  }: ExpressionPillProps,
  ref: Ref<HTMLDivElement>,
) {
  const pillRef = useFocusAfterClose<HTMLDivElement>(isSelected);
  const mergedRef = useMergedRef(pillRef, ref);
  const descriptionId = useId();
  const description = getPillDescription({
    canOpen: onOpen !== undefined,
    canRename: rename !== undefined,
  });
  const [isRenaming, setIsRenaming] = useState(false);
  const isRenameDroppedRef = useRef(false);
  const handleClick = useClickOrDoubleClick(isRenaming ? undefined : onOpen);
  const isInteractive = !readOnly;

  const startRename = () => {
    if (rename?.onStart()) {
      isRenameDroppedRef.current = false;
      setIsRenaming(true);
    }
  };

  const handleRename = (nextName: string) => {
    if (!isRenameDroppedRef.current) {
      rename?.onRename(nextName);
    }
  };

  const handleRemove = () => {
    if (isRenaming) {
      isRenameDroppedRef.current = true;
      setIsRenaming(false);
    }
    onRemove?.();
  };

  const handleDoubleClick = (event: MouseEvent<HTMLDivElement>) => {
    const isOnButton =
      event.target instanceof Element &&
      event.target.closest("button") !== null;
    if (!isRenaming && !isOnButton) {
      startRename();
    }
  };

  const handleRenameClose = (moveFocus: boolean) => {
    setIsRenaming(false);
    if (moveFocus) {
      pillRef.current?.focus();
    }
  };

  const handleKeyDown = (event: KeyboardEvent<HTMLDivElement>) => {
    const isPillFocused = event.target === event.currentTarget;
    if (rename !== undefined && event.key === "F2") {
      event.preventDefault();
      startRename();
    } else if (
      onOpen !== undefined &&
      isPillFocused &&
      (event.key === "Enter" || event.key === " ")
    ) {
      event.preventDefault();
      onOpen();
    }
  };

  return (
    <Flex
      ref={mergedRef}
      className={cx(S.pill, {
        [S.isSelected]: isSelected,
        [S.isRenaming]: isRenaming,
        [S.isReadOnly]: readOnly,
      })}
      align="center"
      gap="sm"
      maw="100%"
      h={PILL_HEIGHT}
      m={PILL_MARGIN}
      pl="0.375rem"
      pr="0.625rem"
      c="text-primary-inverse"
      fz="md"
      fw="bold"
      lh={1.22}
      role={isInteractive ? "group" : undefined}
      aria-label={isInteractive ? name : undefined}
      aria-describedby={description !== undefined ? descriptionId : undefined}
      aria-current={isSelected ? "true" : undefined}
      aria-keyshortcuts={rename !== undefined ? "F2" : undefined}
      tabIndex={isInteractive ? 0 : undefined}
      data-testid="expression-pill"
      onClick={handleClick}
      onDoubleClick={rename !== undefined ? handleDoubleClick : undefined}
      onKeyDown={isInteractive ? handleKeyDown : undefined}
    >
      {description !== undefined && (
        <Box component="span" id={descriptionId} hidden>
          {description}
        </Box>
      )}
      {hasUnappliedChanges && (
        <Tooltip label={t`This formula has changes that aren't applied yet`}>
          <Box
            component="span"
            className={S.unsavedDot}
            w="0.375rem"
            h="0.375rem"
            role="img"
            aria-label={t`Unapplied changes`}
          />
        </Tooltip>
      )}
      <Flex
        component="span"
        className={cx(S.name, {
          [S.isPlaceholder]: isPlaceholder && !isRenaming,
        })}
        align="center"
        miw={0}
        h="1.5rem"
        px="0.25rem"
      >
        {rename !== undefined && isRenaming ? (
          <ExpressionNameInput
            name={name}
            initialValue={isPlaceholder ? "" : rename.name}
            onRename={handleRename}
            onClose={handleRenameClose}
          />
        ) : (
          <Ellipsified fw="inherit" tooltip={name}>
            {name}
          </Ellipsified>
        )}
      </Flex>
      {onRemove != null && (
        <UnstyledButton
          className={S.remove}
          w="1.5rem"
          h="1.5rem"
          // the hover box reaches past the 16px glyph, which keeps its place in the design
          mx="-0.25rem"
          aria-label={t`Remove ${name}`}
          // keeps the focus in an open name field, whose blur would rename the column
          onMouseDown={
            isRenaming ? (event) => event.preventDefault() : undefined
          }
          onClick={handleRemove}
        >
          <Icon name="close" size={16} />
        </UnstyledButton>
      )}
    </Flex>
  );
});
