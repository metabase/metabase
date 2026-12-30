import { useState } from "react";
import { c } from "ttag";

import { FilterPickerBody } from "metabase/querying/filters/components/FilterPicker";
import { getRequiredColumnName } from "metabase/querying/required-filter";
import { Icon, Popover, useStablePopoverPosition } from "metabase/ui";
import type * as Lib from "metabase-lib";

import { FilterPill } from "../FilterPill";

interface MissingRequiredFilterPopoverProps {
  query: Lib.Query;
  violation: Lib.RequiredFilterViolation;
  opened?: boolean;
  onOpenChange?: (opened: boolean) => void;
  onAddFilter: (filter: Lib.Filterable) => void;
}

export function MissingRequiredFilterPopover({
  query,
  violation,
  opened: controlledOpened,
  onOpenChange,
  onAddFilter,
}: MissingRequiredFilterPopoverProps) {
  const [uncontrolledOpened, setUncontrolledOpened] = useState(false);
  const stablePositionProps = useStablePopoverPosition("bottom-start");
  const isOpened = controlledOpened ?? uncontrolledOpened;
  const setOpened = onOpenChange ?? setUncontrolledOpened;
  const columnName = getRequiredColumnName(query, violation);

  return (
    <Popover
      position={stablePositionProps.position}
      middlewares={stablePositionProps.middlewares}
      onClose={stablePositionProps.onClose}
      opened={isOpened}
      transitionProps={{ duration: 0 }}
      onChange={setOpened}
    >
      <Popover.Target>
        <FilterPill
          variant="dashed"
          data-testid="required-filter-pill"
          onClick={() => setOpened(!isOpened)}
        >
          <Icon name="filter" size={12} aria-hidden />
          {c("{0} is a column name").t`${columnName} (required)`}
        </FilterPill>
      </Popover.Target>
      <Popover.Dropdown p={0} data-testid="filter-picker-dropdown">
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
}
