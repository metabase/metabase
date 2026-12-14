import cx from "classnames";
import { useMemo } from "react";

import { FilterPanelPopover } from "metabase/querying/filters/components/FilterPanel/FilterPanelPopover";
import { getFilterItems } from "metabase/querying/filters/components/FilterPanel/utils";
import { Flex } from "metabase/ui";
import type * as Lib from "metabase-lib";
import type { SegmentId } from "metabase-types/api";

import { addSegmentFilter } from "../base-query";
import { useSegmentDropTarget } from "../segment-drag";

import { AddFilterButton } from "./AddFilterButton";
import S from "./FilterPills.module.css";
import D from "./SegmentDropTarget.module.css";

type FilterPillsProps = {
  query: Lib.Query;
  addLabel?: string;
  /** Opens the add button's filter picker on mount. */
  isAddPickerInitiallyOpened?: boolean;
  onChange: (query: Lib.Query) => void;
};

/**
 * The query's filters as pills, and a button that adds one. A segment dropped
 * on them is added as one more.
 */
export const FilterPills = ({
  query,
  addLabel,
  isAddPickerInitiallyOpened,
  onChange,
}: FilterPillsProps) => {
  const items = useMemo(() => getFilterItems(query), [query]);

  const handleSegmentDrop = (segmentId: SegmentId) => {
    const newQuery = addSegmentFilter(query, segmentId);
    if (newQuery !== null) {
      onChange(newQuery);
    }
  };
  const segmentDrop = useSegmentDropTarget({ onDrop: handleSegmentDrop });

  return (
    <Flex
      ref={segmentDrop.setNodeRef}
      className={cx(S.pills, D.target)}
      align="center"
      wrap="wrap"
      gap="sm"
      data-drop-active={segmentDrop.isDragging}
      data-drop-over={segmentDrop.isOver}
      data-testid="analysis-filters"
    >
      {items.map(({ filter, filterIndex, stageIndex }) => (
        <FilterPanelPopover
          key={filterIndex}
          query={query}
          stageIndex={stageIndex}
          filter={filter}
          filterIndex={filterIndex}
          onChange={onChange}
        />
      ))}
      <AddFilterButton
        query={query}
        label={addLabel}
        isInitiallyOpened={isAddPickerInitiallyOpened}
        onChange={onChange}
      />
    </Flex>
  );
};
