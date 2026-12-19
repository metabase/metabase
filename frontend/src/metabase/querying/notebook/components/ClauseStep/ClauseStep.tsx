import type { JSX, KeyboardEvent, ReactNode } from "react";

import { Icon } from "metabase/ui";
import type { ColorName } from "metabase/ui/colors/types";
import type * as Lib from "metabase-lib";

import {
  NotebookCell,
  NotebookCellAdd,
  NotebookCellItem,
} from "../NotebookCell";

import { ClausePopover } from "./ClausePopover";
import S from "./ClauseStep.module.css";
import { ClauseStepDndContext, ClauseStepDndItem } from "./ClauseStepDnd";
import { InlineClauseItem } from "./InlineClauseItem";
import { getEditedColor } from "./edited-color";
import type { PillRename } from "./use-clause-pill";

export { ClauseStepDndContext, ClauseStepDndItem } from "./ClauseStepDnd";

type RenderItemOpts<T> = {
  item: T;
  index: number;
  onOpen?: () => void;
  hasPopover?: boolean;
};

type RenderPopoverOpts<T> = {
  item?: T;
  index?: number;
  onClose: () => void;
};

type InlineItem = {
  clause: Lib.Clause;
  name: string;
  isActive: boolean;
  onOpen: () => void;
  rename?: PillRename;
};

export type ClauseStepProps<T> = {
  color: ColorName;
  items: T[];
  initialAddText?: string;
  readOnly?: boolean;
  isLastOpened?: boolean;
  hasAddButton?: boolean;
  isAddButtonDisabled?: boolean;
  hasRemoveButton?: boolean;
  renderName: (item: T, index: number) => JSX.Element | string;
  renderPopover: (opts: RenderPopoverOpts<T>) => JSX.Element | null;
  // items that open in the step's inline editor instead of a popover
  getInlineItem?: (item: T, index: number) => InlineItem | undefined;
  extraItems?: ReactNode;
  isItemEdited?: (item: T) => boolean;
  onRemove: (item: T, index: number) => void;
  onReorder: (sourceItem: T, targetItem: T) => void;
  "data-testid"?: string;
};

export const ClauseStep = <T,>({
  color,
  items,
  initialAddText,
  readOnly = false,
  isLastOpened = false,
  hasAddButton = !readOnly,
  isAddButtonDisabled = false,
  hasRemoveButton = !readOnly,
  renderName,
  renderPopover,
  getInlineItem,
  extraItems,
  isItemEdited,
  onRemove,
  onReorder,
  ...props
}: ClauseStepProps<T>): JSX.Element => {
  const renderItem = ({
    item,
    index,
    onOpen,
    hasPopover,
  }: RenderItemOpts<T>) => {
    const isEdited = isItemEdited?.(item) ?? false;
    return (
      <ClauseStepDndItem index={index} readOnly={readOnly}>
        <NotebookCellItem
          color={isEdited ? getEditedColor(color) : color}
          readOnly={readOnly}
          aria-current={isEdited ? "true" : undefined}
          onClick={onOpen}
          hasPopover={hasPopover}
        >
          {renderName(item, index)}
          {hasRemoveButton && (
            <Icon
              className={S.closeIcon}
              name="close"
              onClick={(e) => {
                e.stopPropagation();
                onRemove(item, index);
              }}
            />
          )}
        </NotebookCellItem>
      </ClauseStepDndItem>
    );
  };

  const hasPills = items.length > 0 || Boolean(extraItems);
  // the prompt also names the "+"; a control without a name stays out of the tab order
  const addButtonLabel = isAddButtonDisabled ? undefined : initialAddText;
  const isAddButtonFocusable = addButtonLabel !== undefined;

  const renderNewItem = ({ onOpen }: { onOpen: () => void }) => {
    const handleKeyDown = (event: KeyboardEvent) => {
      if (event.key === "Enter") {
        event.preventDefault();
        onOpen();
      } else if (event.key === " ") {
        event.preventDefault();
      }
    };

    // like a native button, Space opens on key up, so a held Space can't type into
    // the search field of the picker
    const handleKeyUp = (event: KeyboardEvent) => {
      if (event.key === " ") {
        onOpen();
      }
    };

    return (
      <NotebookCellAdd
        initialAddText={!hasPills && initialAddText}
        color={color}
        disabled={isAddButtonDisabled}
        role={isAddButtonFocusable ? "button" : undefined}
        tabIndex={isAddButtonFocusable ? 0 : undefined}
        aria-label={addButtonLabel}
        onClick={onOpen}
        onKeyDown={isAddButtonFocusable ? handleKeyDown : undefined}
        onKeyUp={isAddButtonFocusable ? handleKeyUp : undefined}
      />
    );
  };

  return (
    <NotebookCell color={color} data-testid={props["data-testid"]}>
      <ClauseStepDndContext items={items} onReorder={onReorder}>
        {items.map((item, index) => {
          const inlineItem = readOnly
            ? undefined
            : getInlineItem?.(item, index);
          if (inlineItem !== undefined) {
            return (
              <InlineClauseItem
                key={index}
                index={index}
                clause={inlineItem.clause}
                color={color}
                name={inlineItem.name}
                readOnly={readOnly}
                isActive={inlineItem.isActive}
                hasRemoveButton={hasRemoveButton}
                rename={inlineItem.rename}
                onOpen={inlineItem.onOpen}
                onRemove={() => onRemove(item, index)}
              />
            );
          }
          return (
            <ClausePopover
              key={index}
              disabled={readOnly || (isItemEdited?.(item) ?? false)}
              renderItem={(onOpen, hasPopover) =>
                renderItem({ item, index, onOpen, hasPopover })
              }
              renderPopover={(onClose) =>
                renderPopover({ item, index, onClose })
              }
            />
          );
        })}
      </ClauseStepDndContext>
      {extraItems}
      {hasAddButton && (
        <ClausePopover
          isInitiallyOpen={isLastOpened}
          returnFocus={isAddButtonFocusable}
          renderItem={(onOpen) => renderNewItem({ onOpen })}
          renderPopover={(onClose) => renderPopover({ onClose })}
        />
      )}
    </NotebookCell>
  );
};
