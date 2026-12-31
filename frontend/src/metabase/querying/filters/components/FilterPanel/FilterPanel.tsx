import cx from "classnames";
import { useMemo } from "react";

import {
  type RequiredFilterState,
  isLockedRequiredFilter,
} from "metabase/querying/required-filter";
import { Flex } from "metabase/ui";
import * as Lib from "metabase-lib";

import { MissingRequiredFilterPopover } from "../MissingRequiredFilterPopover";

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
