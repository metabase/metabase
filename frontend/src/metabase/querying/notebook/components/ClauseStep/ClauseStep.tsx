import type { JSX, ReactNode } from "react";

import { Icon } from "metabase/ui";
import type { ColorName } from "metabase/ui/colors/types";
import type * as Lib from "metabase-lib";

import type { ExpressionPillRename } from "../ExpressionStep/ExpressionPill";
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
  rename?: ExpressionPillRename;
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
  /** Returns how the step's inline editor opens an item, in place of its popover. */
  getInlineItem?: (item: T, index: number) => InlineItem | undefined;
  /** Pills after the clauses, like the pill of a draft. */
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

  const renderNewItem = ({ onOpen }: { onOpen?: () => void }) => (
    <NotebookCellAdd
      initialAddText={items.length === 0 && initialAddText}
      color={color}
      disabled={isAddButtonDisabled}
      onClick={onOpen}
    />
  );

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
              disabled={readOnly}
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
          renderItem={(onOpen) => renderNewItem({ onOpen })}
          renderPopover={(onClose) => renderPopover({ onClose })}
        />
      )}
    </NotebookCell>
  );
};
