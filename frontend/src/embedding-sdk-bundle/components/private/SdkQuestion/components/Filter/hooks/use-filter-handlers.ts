import type { UpdateQueryHookProps } from "metabase/query_builder";
import type { FilterItem } from "metabase/querying/filters/components/FilterPanel/types";
import * as Lib from "metabase-lib";

import { LAST_STAGE_INDEX } from "../../../utils/stages";

export const useFilterHandlers = ({
  query,
  stageIndex = LAST_STAGE_INDEX,
  onQueryChange,
}: Partial<UpdateQueryHookProps>) => {
  const onAddFilter = (filter: Lib.Filterable) => {
    if (query) {
      const nextQuery = Lib.filter(query, stageIndex, filter);
      onQueryChange?.(nextQuery);
    }
  };

  const onRemoveFilter = (filterItem: FilterItem) => {
    if (query) {
      const nextQuery = Lib.removeClause(
        query,
        filterItem.stageIndex,
        filterItem.filter,
      );
      onQueryChange?.(nextQuery);
    }
  };

  const onUpdateFilter = (
    filterItem: FilterItem,
    nextFilterClause: Lib.Filterable,
  ) => {
    if (query) {
      const nextQuery = Lib.replaceClause(
        query,
        filterItem.stageIndex,
        filterItem.filter,
        nextFilterClause,
      );
      onQueryChange?.(nextQuery);
    }
  };

  return {
    onAddFilter,
    onRemoveFilter,
    onUpdateFilter,
  };
};
