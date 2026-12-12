import { useDraggable } from "@dnd-kit/core";
import cx from "classnames";
import { type KeyboardEvent, type ReactNode, useState } from "react";
import { t } from "ttag";

import { useClickOrDoubleClick } from "metabase/querying/common/hooks/use-click-or-double-click";
import { ActionIcon, Box, Icon } from "metabase/ui";

import S from "../SummarySidebar.module.css";
import type { SummaryDragItem } from "../types";

import { ChipNameInput } from "./ChipNameInput";
import { useWellFieldRef } from "./SummaryWell";

export type WellChipRename = {
  name: string;
  /** Called before the name field opens. Return false to keep it closed. */
  onStart: () => boolean;
  onRename: (name: string) => void;
};

type WellChipProps = {
  drag: Exclude<SummaryDragItem, { kind: "field" }>;
  children: ReactNode;
  /** Offered on a double-click, or F2 from a control of the chip, when set. */
  rename?: WellChipRename;
  /** True while the chip's formula is open in the formula bar. */
  isSelected?: boolean;
  /** When set, a click, Enter, or Space opens the chip's formula, and the chip is a tab stop. */
  onEditFormula?: () => void;
  onRemove: () => void;
};

export function WellChip({
  drag,
  children,
  rename,
  isSelected = false,
  onEditFormula,
  onRemove,
}: WellChipProps) {
  const { label, key } = drag.item;
  const renameShortcut = rename ? "F2" : undefined;
  const wellFieldRef = useWellFieldRef();
  const [isRenaming, setIsRenaming] = useState(false);
  const { listeners, setNodeRef, isDragging } = useDraggable({
    id: `chip:${drag.kind}:${key}`,
    data: drag,
  });
  const handleFormulaClick = useClickOrDoubleClick(
    isRenaming ? undefined : onEditFormula,
  );

  const startRename = () => {
    if (rename?.onStart()) {
      setIsRenaming(true);
    }
  };

  const handleKeyDown = (event: KeyboardEvent<HTMLDivElement>) => {
    const isChipFocused = event.target === event.currentTarget;
    if (rename && event.key === "F2") {
      event.preventDefault();
      startRename();
    } else if (
      onEditFormula &&
      isChipFocused &&
      (event.key === "Enter" || event.key === " ")
    ) {
      event.preventDefault();
      onEditFormula();
    }
  };

  const handleRemoveClick = () => {
    onRemove();
    // Focus after the chip unmounts. Focusing right away would blur an open name field,
    // whose rename would bring back the removed chip.
    window.setTimeout(() => wellFieldRef?.current?.focus());
  };

  const handleRenameClose = (moveFocus: boolean) => {
    setIsRenaming(false);
    if (moveFocus) {
      wellFieldRef?.current?.focus();
    }
  };

  return (
    <Box
      ref={setNodeRef}
      className={cx(S.chip, {
        [S.isDragging]: isDragging,
        [S.isSelected]: isSelected || isRenaming,
      })}
      data-testid="summary-well-item"
      {...listeners}
      role={onEditFormula ? "group" : undefined}
      aria-label={onEditFormula ? label : undefined}
      aria-description={
        onEditFormula
          ? t`Press Enter or Space to open the formula in the formula bar`
          : undefined
      }
      aria-current={onEditFormula && isSelected ? "true" : undefined}
      tabIndex={onEditFormula ? 0 : undefined}
      aria-keyshortcuts={renameShortcut}
      onClick={handleFormulaClick}
      onDoubleClick={rename ? startRename : undefined}
      onKeyDown={rename || onEditFormula ? handleKeyDown : undefined}
    >
      {rename && isRenaming ? (
        <ChipNameInput
          name={rename.name}
          onRename={rename.onRename}
          onClose={handleRenameClose}
        />
      ) : (
        children
      )}
      <ActionIcon
        className={S.chipRemove}
        size="sm"
        variant="subtle"
        c="inherit"
        aria-label={t`Remove ${label}`}
        aria-keyshortcuts={renameShortcut}
        // keeps an open name field from renaming the chip before the click removes it
        onMouseDown={(event) => event.preventDefault()}
        onClick={handleRemoveClick}
      >
        <Icon name="close" size={12} />
      </ActionIcon>
    </Box>
  );
}
