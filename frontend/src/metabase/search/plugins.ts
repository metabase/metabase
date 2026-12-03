import type { SearchFilterComponent } from "metabase/common/search/types";
import { definePluginSlot } from "metabase/plugins";

const getDefaultSearchFilters = () => ({
  // Leaving type unset hides the filter.
  CuratedFilter: {} as SearchFilterComponent<"curated">,
});

export const PLUGIN_SEARCH_FILTERS = definePluginSlot(getDefaultSearchFilters);
