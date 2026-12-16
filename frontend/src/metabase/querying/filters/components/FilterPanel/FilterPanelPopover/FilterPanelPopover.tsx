import { useMemo, useState } from "react";

import { useLocale } from "metabase/common/hooks";
import { useTranslateContent } from "metabase/content-translation/hooks";
import { FilterPicker } from "metabase/querying/filters/components/FilterPicker";
import { getTranslatedFilterDisplayName } from "metabase/querying/filters/utils/display";
import { Popover, useStablePopoverPosition } from "metabase/ui";
import { PreventPopoverExitProvider } from "metabase/ui/components/utils/PreventPopoverExit";
import * as Lib from "metabase-lib";

import { FilterPill } from "../FilterPill";

interface FilterPanelPopoverProps {
  query: Lib.Query;
  stageIndex: number;
  filter: Lib.FilterClause;
  onChange: (query: Lib.Query) => void;
}

export function FilterPanelPopover({
  query,
  stageIndex,
  filter,
  onChange,
}: FilterPanelPopoverProps) {
  const [isOpened, setIsOpened] = useState(false);
  const [openedFilterItem, setOpenedFilterItem] = useState({
    filter,
    stageIndex,
  });
  const stablePositionProps = useStablePopoverPosition("bottom-start");
  const tc = useTranslateContent();
  const { locale } = useLocale();

  const translatedFilterName = useMemo(
    () => getTranslatedFilterDisplayName(query, stageIndex, filter, tc, locale),
    [query, stageIndex, filter, tc, locale],
  );

  const handleToggle = () => {
    if (!isOpened) {
      setOpenedFilterItem({ filter, stageIndex });
    }
    setIsOpened(!isOpened);
  };

  /**
   * Pills are keyed by position, so another filter can take this pill's place while the
   * popover is open. The opened filter is found by its clause.
   */
  const openedFilterIndex = getFilterIndex(query, openedFilterItem);

  const handleChange = (newFilter: Lib.Clause | Lib.SegmentMetadata) => {
    if (openedFilterIndex >= 0) {
      onChange(
        Lib.replaceClause(
          query,
          openedFilterItem.stageIndex,
          openedFilterItem.filter,
          newFilter,
        ),
      );
    }
    setIsOpened(false);
  };

  const handleRemove = () => {
    onChange(Lib.removeClause(query, stageIndex, filter));
    setIsOpened(false);
  };

  return (
    <PreventPopoverExitProvider>
      <Popover
        position={stablePositionProps.position}
        middlewares={stablePositionProps.middlewares}
        onClose={stablePositionProps.onClose}
        opened={isOpened}
        transitionProps={{ duration: 0 }}
        onChange={setIsOpened}
      >
        <Popover.Target>
          <FilterPill onClick={handleToggle} onRemoveClick={handleRemove}>
            {translatedFilterName}
          </FilterPill>
        </Popover.Target>
        <Popover.Dropdown data-testid="filter-picker-dropdown">
          <FilterPicker
            query={query}
            stageIndex={openedFilterItem.stageIndex}
            filter={openedFilterItem.filter}
            filterIndex={openedFilterIndex >= 0 ? openedFilterIndex : undefined}
            withFormulaEditor
            onSelect={handleChange}
            onClose={() => setIsOpened(false)}
          />
        </Popover.Dropdown>
      </Popover>
    </PreventPopoverExitProvider>
  );
}

function getFilterIndex(
  query: Lib.Query,
  { filter, stageIndex }: { filter: Lib.FilterClause; stageIndex: number },
): number {
  if (stageIndex >= Lib.stageCount(query)) {
    return -1;
  }
  return Lib.filters(query, stageIndex).findIndex((clause) =>
    Lib.isSameClause(clause, filter),
  );
}
