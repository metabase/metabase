import { useMemo, useState } from "react";

import { useLocale } from "metabase/common/hooks";
import { useTranslateContent } from "metabase/content-translation/hooks";
import { FilterPicker } from "metabase/querying/filters/components/FilterPicker";
import { getTranslatedFilterDisplayName } from "metabase/querying/filters/utils/display";
import { Popover, useStablePopoverPosition } from "metabase/ui";
import * as Lib from "metabase-lib";

import { FilterPill } from "../../FilterPill";

interface FilterPanelPopoverProps {
  query: Lib.Query;
  stageIndex: number;
  filter: Lib.FilterClause;
  filterIndex: number;
  isRemovable: boolean;
  allowColumnChange?: boolean;
  onChange: (query: Lib.Query) => void;
}

export function FilterPanelPopover({
  query,
  stageIndex,
  filter,
  filterIndex,
  isRemovable,
  allowColumnChange,
  onChange,
}: FilterPanelPopoverProps) {
  const [isOpened, setIsOpened] = useState(false);
  const stablePositionProps = useStablePopoverPosition("bottom-start");
  const tc = useTranslateContent();
  const { locale } = useLocale();

  const translatedFilterName = useMemo(
    () => getTranslatedFilterDisplayName(query, stageIndex, filter, tc, locale),
    [query, stageIndex, filter, tc, locale],
  );

  const handleChange = (newFilter: Lib.Clause | Lib.SegmentMetadata) => {
    onChange(Lib.replaceClause(query, stageIndex, filter, newFilter));
    setIsOpened(false);
  };

  const handleRemove = () => {
    onChange(Lib.removeClause(query, stageIndex, filter));
    setIsOpened(false);
  };

  return (
    <Popover
      position={stablePositionProps.position}
      middlewares={stablePositionProps.middlewares}
      onClose={stablePositionProps.onClose}
      opened={isOpened}
      transitionProps={{ duration: 0 }}
      onChange={setIsOpened}
    >
      <Popover.Target>
        <FilterPill
          onClick={() => setIsOpened((isOpened) => !isOpened)}
          onRemoveClick={isRemovable ? handleRemove : undefined}
        >
          {translatedFilterName}
        </FilterPill>
      </Popover.Target>
      <Popover.Dropdown data-testid="filter-picker-dropdown">
        <FilterPicker
          query={query}
          stageIndex={stageIndex}
          filter={filter}
          filterIndex={filterIndex}
          allowColumnChange={allowColumnChange}
          onSelect={handleChange}
        />
      </Popover.Dropdown>
    </Popover>
  );
}
