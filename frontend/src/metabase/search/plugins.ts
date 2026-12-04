import type { SearchFilterComponent } from "metabase/common/search/types";
import { type RemoteSyncOpts, definePluginSlot } from "metabase/plugins";

const getDefaultSearchFilters = () => ({
  getVerifiedFilter: (
    _opts: RemoteSyncOpts,
  ): SearchFilterComponent<"verified"> | null => null,
});

export const PLUGIN_SEARCH_FILTERS = definePluginSlot(getDefaultSearchFilters);
