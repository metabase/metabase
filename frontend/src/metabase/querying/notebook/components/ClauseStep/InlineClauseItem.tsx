import {
  type KeyboardEvent,
  type MouseEvent,
  useId,
  useLayoutEffect,
  useRef,
  useState,
} from "react";
import { t } from "ttag";

import { useClickOrDoubleClick } from "metabase/querying/common/hooks/use-click-or-double-click";
import { Box, Icon, UnstyledButton } from "metabase/ui";
import type { ColorName } from "metabase/ui/colors/types";
import * as Lib from "metabase-lib";

import { ExpressionNameInput } from "../ExpressionStep/ExpressionNameInput";
import type { ExpressionPillRename } from "../ExpressionStep/ExpressionPill";
import { useFocusAfterClose } from "../ExpressionStep/use-focus-after-close";
import { NotebookCellItem } from "../NotebookCell";

import { ClauseStepDndItem } from "./ClauseStepDnd";
import S from "./InlineClauseItem.module.css";

const ACTIVE_COLORS: Partial<Record<ColorName, ColorName>> = {
  "core-filter": "button-filled-filter-default",
  // no summarize token is darker; this green is the next shade of the summarize color
  "core-summarize": "button-filled-positive-default",
};

type InlineClauseItemProps = {
  /** The position of a sortable clause. A draft has none. */
  index?: number;
  /** The clause at this position, so that a rename can't go to another clause. */
  clause?: Lib.Clause;
  color: ColorName;
  name: string;
  readOnly: boolean;
  isActive: boolean;
  hasRemoveButton: boolean;
  /** The name is a placeholder, which a rename starts without. */
  isPlaceholder?: boolean;
  rename?: ExpressionPillRename;
  onOpen?: () => void;
  onRemove: () => void;
};

/**
 * A pill of the step's inline editor: a clause that it opens with Enter, Space or a
 * click, or the pill of a draft. With `rename`, a double-click or F2 renames it, and a
 * single click waits until it can't become a double-click.
 *
 * Pills are keyed by position, so a rename ends without a change when another clause
 * takes this position, or when the pill goes away.
 */
export function InlineClauseItem({
  index,
  clause,
  color,
  name,
  readOnly,
  isActive,
  hasRemoveButton,
  isPlaceholder = false,
  rename,
  onOpen,
  onRemove,
}: InlineClauseItemProps) {
  const pillRef = useFocusAfterClose<HTMLDivElement>(isActive);
  const descriptionId = useId();
  const [isRenaming, setIsRenaming] = useState(false);
  const renamedClauseRef = useRef<Lib.Clause | undefined>(undefined);
  const isRenameDroppedRef = useRef(false);
  const delayedOpen = useClickOrDoubleClick(isRenaming ? undefined : onOpen);
  const handleClick = rename !== undefined ? delayedOpen : onOpen;
  const isFocusable = onOpen !== undefined || rename !== undefined;
  const description = getItemDescription({
    canOpen: onOpen !== undefined,
    canRename: rename !== undefined,
  });

  useLayoutEffect(() => {
    const renamedClause = renamedClauseRef.current;
    const isClauseReplaced =
      renamedClause !== undefined &&
      (clause === undefined || !Lib.isSameClause(renamedClause, clause));
    if (isRenaming && isClauseReplaced) {
      isRenameDroppedRef.current = true;
      setIsRenaming(false);
    }
  }, [clause, isRenaming]);

  useLayoutEffect(
    () => () => {
      isRenameDroppedRef.current = true;
    },
    [],
  );

  const startRename = () => {
    if (rename?.onStart()) {
      renamedClauseRef.current = clause;
      isRenameDroppedRef.current = false;
      setIsRenaming(true);
    }
  };

  const handleRename = (nextName: string) => {
    if (!isRenameDroppedRef.current) {
      rename?.onRename(nextName);
    }
  };

  const handleDoubleClick = (event: MouseEvent) => {
    const isOnControl =
      event.target instanceof Element &&
      event.target.closest("button, input") !== null;
    if (!isRenaming && !isOnControl) {
      startRename();
    }
  };

  const handleKeyDown = (event: KeyboardEvent<HTMLDivElement>) => {
    if (event.target !== event.currentTarget) {
      return;
    }
    if (rename !== undefined && event.key === "F2") {
      event.preventDefault();
      startRename();
    } else if (
      onOpen !== undefined &&
      (event.key === "Enter" || event.key === " ")
    ) {
      event.preventDefault();
      onOpen();
    }
  };

  const handleRenameClose = (moveFocus: boolean) => {
    setIsRenaming(false);
    if (moveFocus) {
      pillRef.current?.focus();
    }
  };

  const item = (
    <NotebookCellItem
      ref={pillRef}
      className={S.pill}
      color={isActive ? (ACTIVE_COLORS[color] ?? color) : color}
      readOnly={readOnly}
      role={isFocusable ? "group" : undefined}
      tabIndex={isFocusable ? 0 : undefined}
      aria-label={isFocusable ? name : undefined}
      aria-current={isActive ? "true" : undefined}
      aria-describedby={description !== undefined ? descriptionId : undefined}
      aria-keyshortcuts={rename !== undefined ? "F2" : undefined}
      onClick={handleClick}
      onDoubleClick={rename !== undefined ? handleDoubleClick : undefined}
      onKeyDown={isFocusable ? handleKeyDown : undefined}
    >
      {description !== undefined && (
        <Box component="span" id={descriptionId} hidden>
          {description}
        </Box>
      )}
      {rename !== undefined && isRenaming ? (
        <Box component="span" className={S.nameField} px="0.25rem">
          <ExpressionNameInput
            name={rename.name}
            initialValue={isPlaceholder ? "" : rename.name}
            onRename={handleRename}
            onClose={handleRenameClose}
          />
        </Box>
      ) : (
        name
      )}
      {hasRemoveButton && (
        <UnstyledButton
          className={S.remove}
          ml="sm"
          aria-label={t`Remove ${name}`}
          // keeps the focus in an open name field, whose blur would rename the clause
          onMouseDown={
            isRenaming ? (event) => event.preventDefault() : undefined
          }
          onClick={(event) => {
            event.stopPropagation();
            onRemove();
          }}
        >
          <Icon name="close" />
        </UnstyledButton>
      )}
    </NotebookCellItem>
  );

  if (index === undefined) {
    return item;
  }
  return (
    <ClauseStepDndItem
      index={index}
      readOnly={readOnly}
      hasSortableAttributes={false}
    >
      {item}
    </ClauseStepDndItem>
  );
}

function getItemDescription({
  canOpen,
  canRename,
}: {
  canOpen: boolean;
  canRename: boolean;
}): string | undefined {
  if (canOpen && canRename) {
    return t`Press Enter or Space to edit the formula, or F2 to rename it`;
  }
  if (canOpen) {
    return t`Press Enter or Space to edit the formula`;
  }
  if (canRename) {
    return t`Press F2 to rename it`;
  }
  return undefined;
}
