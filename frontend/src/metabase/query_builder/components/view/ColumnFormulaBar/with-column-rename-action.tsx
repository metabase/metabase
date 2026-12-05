import { type ComponentType, useEffect, useRef } from "react";

import {
  type ClickAction,
  type ClickActionPopoverProps,
  isPopoverClickAction,
} from "metabase/visualizations/types";
import type { VisualizationSettings } from "metabase-types/api";

const FORMATTING_ACTION_NAME = "formatting";

type ColumnRenamePopoverProps = ClickActionPopoverProps & {
  FormattingPopover: ComponentType<ClickActionPopoverProps>;
  columnKey: string;
  onRename: (settings: VisualizationSettings) => void;
};

function getColumnTitle(
  settings: VisualizationSettings | undefined,
  columnKey: string,
) {
  return settings?.column_settings?.[columnKey]?.column_title;
}

/**
 * Shows the typed column title in the header while the popover is open, and renames the column
 * once it closes. The title input saves while the user types, so a rename on every save would
 * rerun the query between keystrokes.
 */
function ColumnRenamePopover({
  FormattingPopover,
  columnKey,
  onRename,
  onUpdateVisualizationSettings,
  ...props
}: ColumnRenamePopoverProps) {
  const renamedSettingsRef = useRef<VisualizationSettings | null>(null);
  const isClosedRef = useRef(false);

  useEffect(() => {
    isClosedRef.current = false;
    return () => {
      isClosedRef.current = true;
      if (renamedSettingsRef.current) {
        onRename(renamedSettingsRef.current);
        renamedSettingsRef.current = null;
      }
    };
  }, [onRename]);

  const handleUpdateSettings = (settings: VisualizationSettings) => {
    const currentSettings = props.series?.[0].card.visualization_settings;
    const isRenamed =
      getColumnTitle(settings, columnKey) !==
      getColumnTitle(currentSettings, columnKey);
    onUpdateVisualizationSettings(settings);
    if (isRenamed || renamedSettingsRef.current) {
      renamedSettingsRef.current = settings;
    }
    // The title input can save its last change after the popover closed.
    if (isClosedRef.current && renamedSettingsRef.current) {
      onRename(renamedSettingsRef.current);
      renamedSettingsRef.current = null;
    }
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
  onRename: (settings: VisualizationSettings) => void,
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
          onRename={onRename}
        />
      ),
    };
  });
}
