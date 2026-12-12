import { t } from "ttag";

import { Box, Icon, UnstyledButton } from "metabase/ui";
import type { ColorName } from "metabase/ui/colors/types";
import type * as Lib from "metabase-lib";

import { NotebookCellItem } from "../NotebookCell";

import { ClauseStepDndItem } from "./ClauseStepDnd";
import { ExpressionNameInput } from "./ExpressionNameInput";
import S from "./InlineClauseItem.module.css";
import { getEditedColor } from "./edited-color";
import { type PillRename, useClausePill } from "./use-clause-pill";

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
  rename?: PillRename;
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
  const isFocusable = onOpen !== undefined || rename !== undefined;
  const {
    pillRef,
    isRenaming,
    description,
    descriptionId,
    handleRename,
    handleRenameClose,
    handleKeyDown,
    pillProps,
  } = useClausePill({
    isSelected: isActive,
    clause,
    rename,
    renamedItem: "clause",
    renameKeyTarget: "pill",
    onOpen,
  });

  const item = (
    <NotebookCellItem
      ref={pillRef}
      className={S.pill}
      color={isActive ? getEditedColor(color) : color}
      readOnly={readOnly}
      role={isFocusable ? "group" : undefined}
      tabIndex={isFocusable ? 0 : undefined}
      aria-label={isFocusable ? name : undefined}
      aria-current={isActive ? "true" : undefined}
      {...pillProps}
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
