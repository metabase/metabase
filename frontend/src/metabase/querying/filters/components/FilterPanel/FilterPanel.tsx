import cx from "classnames";
import { useMemo, useState } from "react";
import { c } from "ttag";

import { FilterPickerBody } from "metabase/querying/filters/components/FilterPicker";
import {
  type RequiredFilterState,
  getRequiredColumnName,
  isLockedRequiredFilter,
} from "metabase/querying/required-filter";
import {
  Flex,
  Icon,
  Popover,
  UnstyledButton,
  useStablePopoverPosition,
} from "metabase/ui";
import * as Lib from "metabase-lib";

import S from "./FilterPanel.module.css";
import { FilterPanelPopover } from "./FilterPanelPopover";
import { getFilterItems } from "./utils";

interface FilterPanelProps {
  query: Lib.Query;
  requiredFilter?: RequiredFilterState;
  isRequiredFilterPickerOpen?: boolean;
  onRequiredFilterPickerOpenChange?: (opened: boolean) => void;
  onChange: (query: Lib.Query) => void;
  className?: string;
}

export function FilterPanel({
  query,
  requiredFilter,
  isRequiredFilterPickerOpen,
  onRequiredFilterPickerOpenChange,
  onChange,
  className,
}: FilterPanelProps) {
  const items = useMemo(() => getFilterItems(query), [query]);
  const missingRequiredFilter = requiredFilter?.violation ?? null;

  const handleChange = (query: Lib.Query) => {
    onChange(Lib.dropEmptyStages(query));
  };

  if (items.length === 0 && missingRequiredFilter == null) {
    return null;
  }

  return (
    <Flex
      className={cx(S.FilterPanelRoot, className)}
      align="center"
      wrap="wrap"
      gap="sm"
      py="sm"
      data-testid="qb-filters-panel"
    >
      {missingRequiredFilter != null && (
        <MissingRequiredFilterPopover
          query={query}
          violation={missingRequiredFilter}
          opened={isRequiredFilterPickerOpen}
          onOpenChange={onRequiredFilterPickerOpenChange}
          onAddFilter={(filter) => handleChange(Lib.filter(query, 0, filter))}
        />
      )}
      {items.map(({ filter, filterIndex, stageIndex }, itemIndex) => {
        const isLocked = isLockedRequiredFilter(
          requiredFilter,
          query,
          stageIndex,
          filter,
        );
        return (
          <FilterPanelPopover
            key={itemIndex}
            query={query}
            stageIndex={stageIndex}
            filter={filter}
            filterIndex={filterIndex}
            isRemovable={!isLocked}
            allowColumnChange={!isLocked}
            onChange={handleChange}
          />
        );
      })}
    </Flex>
  );
}

interface MissingRequiredFilterPopoverProps {
  query: Lib.Query;
  violation: Lib.RequiredFilterViolation;
  opened?: boolean;
  onOpenChange?: (opened: boolean) => void;
  onAddFilter: (filter: Lib.Filterable) => void;
}

function MissingRequiredFilterPopover({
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
        <UnstyledButton
          type="button"
          className={S.MissingRequiredFilterPill}
          data-testid="required-filter-pill"
          onClick={() => setOpened(!isOpened)}
        >
          <Icon name="filter" size={12} aria-hidden />
          {c("{0} is a column name").t`${columnName} (required)`}
        </UnstyledButton>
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
