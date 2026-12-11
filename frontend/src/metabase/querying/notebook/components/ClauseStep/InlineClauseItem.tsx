import {
  type KeyboardEvent,
  type MouseEvent,
  type ReactNode,
  useRef,
  useState,
} from "react";

import { useClickOrDoubleClick } from "metabase/querying/common/hooks/use-click-or-double-click";
import { Icon } from "metabase/ui";
import type { ColorName } from "metabase/ui/colors/types";

import { ExpressionNameInput } from "../ExpressionStep/ExpressionNameInput";
import type { ExpressionPillRename } from "../ExpressionStep/ExpressionPill";
import { NotebookCellItem } from "../NotebookCell";

import S from "./ClauseStep.module.css";
import { ClauseStepDndItem } from "./ClauseStepDnd";

type InlineClauseItemProps = {
  /** The position of a sortable clause. A draft has none. */
  index?: number;
  color: ColorName;
  name: ReactNode;
  readOnly: boolean;
  hasRemoveButton: boolean;
  /** The name is a placeholder, which a rename starts without. */
  isPlaceholder?: boolean;
  rename?: ExpressionPillRename;
  onOpen?: () => void;
  onRemove: () => void;
};

/**
 * A clause that the step's inline editor opens. With `rename`, a double-click or F2
 * renames it, and a single click waits until it can't become a double-click.
 */
export function InlineClauseItem({
  index,
  color,
  name,
  readOnly,
  hasRemoveButton,
  isPlaceholder = false,
  rename,
  onOpen,
  onRemove,
}: InlineClauseItemProps) {
  const itemRef = useRef<HTMLDivElement>(null);
  const [isRenaming, setIsRenaming] = useState(false);
  const delayedOpen = useClickOrDoubleClick(isRenaming ? undefined : onOpen);
  const handleClick = rename !== undefined ? delayedOpen : onOpen;

  const startRename = () => {
    if (rename?.onStart()) {
      setIsRenaming(true);
    }
  };

  const handleDoubleClick = (event: MouseEvent) => {
    const isOnControl =
      event.target instanceof Element &&
      event.target.closest("button, input, .Icon") !== null;
    if (!isRenaming && !isOnControl) {
      startRename();
    }
  };

  const handleKeyDown = (event: KeyboardEvent<HTMLDivElement>) => {
    if (event.key === "F2" && event.target === event.currentTarget) {
      event.preventDefault();
      startRename();
    }
  };

  const handleRenameClose = (moveFocus: boolean) => {
    setIsRenaming(false);
    if (moveFocus) {
      itemRef.current?.focus();
    }
  };

  const item = (
    <NotebookCellItem
      color={color}
      readOnly={readOnly}
      onClick={handleClick}
      onDoubleClick={rename !== undefined ? handleDoubleClick : undefined}
    >
      {rename !== undefined && isRenaming ? (
        <ExpressionNameInput
          name={rename.name}
          initialValue={isPlaceholder ? "" : rename.name}
          onRename={rename.onRename}
          onClose={handleRenameClose}
        />
      ) : (
        name
      )}
      {hasRemoveButton && (
        <Icon
          className={S.closeIcon}
          name="close"
          onClick={(event) => {
            event.stopPropagation();
            onRemove();
          }}
        />
      )}
    </NotebookCellItem>
  );

  if (index === undefined) {
    return item;
  }
  return (
    <ClauseStepDndItem
      ref={itemRef}
      index={index}
      readOnly={readOnly}
      onKeyDown={rename !== undefined ? handleKeyDown : undefined}
    >
      {item}
    </ClauseStepDndItem>
  );
}
