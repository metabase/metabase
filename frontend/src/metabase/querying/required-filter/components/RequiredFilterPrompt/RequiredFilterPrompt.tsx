import { type ReactNode, useEffect, useRef, useState } from "react";

import { FilterPickerBody } from "metabase/querying/filters/components/FilterPicker";
import { Anchor, Popover } from "metabase/ui";
import type * as Lib from "metabase-lib";

import { getRequiredColumnName } from "../../utils";

type RequiredFilterPromptProps = {
  query: Lib.Query;
  violation: Lib.RequiredFilterViolation;
  message: (columnTrigger: ReactNode) => ReactNode;
  /** When provided, clicking the column name calls this instead of opening an inline popover. */
  onTriggerClick?: () => void;
  /** When omitted (along with `onTriggerClick`), renders the column name as plain text. */
  onAddFilter?: (filter: Lib.Filterable) => void;
};

/**
 * Renders a required-filter prompt sentence where the required column name either
 * delegates to `onTriggerClick` or opens an inline filter value picker for that column.
 */
export function RequiredFilterPrompt({
  query,
  violation,
  message,
  onTriggerClick,
  onAddFilter,
}: RequiredFilterPromptProps) {
  const [opened, setOpened] = useState(false);
  const triggerRef = useRef<HTMLButtonElement>(null);
  const escapePressedRef = useRef(false);
  const shouldReturnFocusRef = useRef(false);
  const columnName = getRequiredColumnName(query, violation);

  // Mantine's `returnFocus` captures `document.activeElement` in an effect after
  // FilterPicker's `autoFocus` moves focus into the dropdown. Record Escape on
  // `window` capture (before Mantine's portal capture closes/unmounts the
  // dropdown) so `handleOpenedChange(false)` marks focus to return once closed,
  // without stealing focus on outside clicks or nested-menu Escape presses.
  useEffect(() => {
    if (!opened) {
      if (shouldReturnFocusRef.current) {
        shouldReturnFocusRef.current = false;
        triggerRef.current?.focus({ preventScroll: true });
      }
      return;
    }

    let resetTimer: number | undefined;
    const handleWindowKeyDown = (event: globalThis.KeyboardEvent) => {
      if (event.key === "Escape") {
        escapePressedRef.current = true;
        window.clearTimeout(resetTimer);
        resetTimer = window.setTimeout(() => {
          escapePressedRef.current = false;
        }, 0);
      }
    };

    window.addEventListener("keydown", handleWindowKeyDown, true);
    return () => {
      window.clearTimeout(resetTimer);
      window.removeEventListener("keydown", handleWindowKeyDown, true);
    };
  }, [opened]);

  if (onTriggerClick) {
    return (
      <>
        {message(
          <Anchor
            key="required-filter-column-trigger"
            component="button"
            type="button"
            fz="inherit"
            fw="inherit"
            lh="inherit"
            onClick={onTriggerClick}
          >
            {columnName}
          </Anchor>,
        )}
      </>
    );
  }

  if (!onAddFilter) {
    return <>{message(columnName)}</>;
  }

  const handleOpenedChange = (nextOpened: boolean) => {
    if (!nextOpened && escapePressedRef.current) {
      escapePressedRef.current = false;
      shouldReturnFocusRef.current = true;
    }
    setOpened(nextOpened);
  };

  const columnTrigger = (
    <Popover
      key="required-filter-column-trigger"
      opened={opened}
      onChange={handleOpenedChange}
      position="bottom"
      withinPortal
    >
      <Popover.Target>
        <Anchor
          ref={triggerRef}
          component="button"
          type="button"
          fz="inherit"
          fw="inherit"
          lh="inherit"
          onClick={() => setOpened((prev) => !prev)}
        >
          {columnName}
        </Anchor>
      </Popover.Target>
      <Popover.Dropdown p={0}>
        <FilterPickerBody
          query={query}
          stageIndex={0}
          column={violation.column}
          isNew
          onChange={(filter) => {
            onAddFilter(filter);
            setOpened(false);
          }}
        />
      </Popover.Dropdown>
    </Popover>
  );

  return <>{message(columnTrigger)}</>;
}
