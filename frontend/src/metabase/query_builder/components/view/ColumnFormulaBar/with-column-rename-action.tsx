import { type ComponentType, useEffect, useRef } from "react";

import {
  type ClickAction,
  type ClickActionPopoverProps,
  isPopoverClickAction,
} from "metabase/visualizations/types";
import type { VisualizationSettings } from "metabase-types/api";

import { getColumnTitle } from "../../../utils/column-title-rename";

const FORMATTING_ACTION_NAME = "formatting";

type ColumnRenamePopoverProps = ClickActionPopoverProps & {
  FormattingPopover: ComponentType<ClickActionPopoverProps>;
  columnKey: string;
  onTitleChange: (columnKey: string) => void;
};

/**
 * Wraps the formatting popover of a column header. When the popover closes, it calls
 * `onTitleChange` with the column key if the column title changed while the popover was open.
 *
 * The title input saves while the user types, and a rename on each save would run the query
 * again between keystrokes. The input saves its last change before this component reports.
 */
function ColumnRenamePopover({
  FormattingPopover,
  columnKey,
  onTitleChange,
  onUpdateVisualizationSettings,
  ...props
}: ColumnRenamePopoverProps) {
  const isTitleChangedRef = useRef(false);

  useEffect(
    () => () => {
      if (isTitleChangedRef.current) {
        onTitleChange(columnKey);
      }
    },
    [columnKey, onTitleChange],
  );

  const handleUpdateSettings = (settings: VisualizationSettings) => {
    const currentSettings = props.series?.[0]?.card.visualization_settings;
    if (
      getColumnTitle(settings, columnKey) !==
      getColumnTitle(currentSettings, columnKey)
    ) {
      isTitleChangedRef.current = true;
    }
    onUpdateVisualizationSettings(settings);
  };

  return (
    <FormattingPopover
      {...props}
      onUpdateVisualizationSettings={handleUpdateSettings}
    />
  );
}

export function withColumnRenameAction(
  actions: ClickAction[],
  columnKey: string,
  onTitleChange: (columnKey: string) => void,
): ClickAction[] {
  return actions.map((action) => {
    if (
      action.name !== FORMATTING_ACTION_NAME ||
      !isPopoverClickAction(action)
    ) {
      return action;
    }
    const FormattingPopover = action.popover;
    return {
      ...action,
      popover: (props: ClickActionPopoverProps) => (
        <ColumnRenamePopover
          {...props}
          FormattingPopover={FormattingPopover}
          columnKey={columnKey}
          onTitleChange={onTitleChange}
        />
      ),
    };
  });
}
