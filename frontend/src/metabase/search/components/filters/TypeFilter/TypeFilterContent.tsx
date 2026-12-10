import { useId, useMemo, useState } from "react";
import _ from "underscore";

import { useSearchQuery } from "metabase/api";
import {
  getFiltersFromLocation,
  getSearchTextFromLocation,
} from "metabase/common/search";
import {
  SearchFilterKeys,
  enabledSearchTypes,
} from "metabase/common/search/constants";
import type { SearchFilterDropdown } from "metabase/common/search/types";
import { getTranslatedEntityName } from "metabase/common/utils/model-names";
import type { Location } from "metabase/router";
import { useLocation } from "metabase/router";
import { SearchFilterPopoverWrapper } from "metabase/search/components/SearchFilterPopoverWrapper";
import { getSearchAppQuery } from "metabase/search/containers/search-app-query";
import { Checkbox, Group, Stack, Text } from "metabase/ui";
import type { EnabledSearchModel, SearchRequest } from "metabase-types/api";

/**
 * The request that lists the types, with their counts, for the search on the page. With no type selected, the page's
 * own search has them, so this is that request and the response comes from the cache. With a type selected, the
 * page's search only has that type, so this asks for the types of the same search without it.
 */
function getTypesQuery(location: Location): SearchRequest {
  const filters = getFiltersFromLocation(location);
  if (filters[SearchFilterKeys.Type] == null) {
    return getSearchAppQuery(location);
  }
  // URL filter values are untyped strings, as in the page's search; the API parses them.
  return {
    q: getSearchTextFromLocation(location),
    ..._.omit(filters, SearchFilterKeys.Type),
    include_dashboard_questions: true,
    context: "type-filter",
  } as SearchRequest;
}

export const TypeFilterContent: SearchFilterDropdown<"type">["ContentComponent"] =
  ({ value, onChange, width }) => {
    const location = useLocation();
    const query = useMemo(() => getTypesQuery(location), [location]);
    const { data: response, isLoading } = useSearchQuery(query);

    const [selectedTypes, setSelectedTypes] = useState<EnabledSearchModel[]>(
      value ?? [],
    );
    // When the applied types change while the popover is open, as on browser Back, drop the unapplied selection.
    // Compared as a set, since the parent can pass a new array on every render, in URL order.
    const valueKey = [...(value ?? [])].sort().join(",");
    const [appliedKey, setAppliedKey] = useState(valueKey);
    if (valueKey !== appliedKey) {
      setAppliedKey(valueKey);
      setSelectedTypes(value ?? []);
    }

    // Types past the result cap, and every type on the deprecated in-place engine, come without a count.
    const modelCounts = response?.model_counts;
    const availableModels: string[] = [
      ...Object.keys(modelCounts ?? {}),
      ...(response?.available_models ?? []),
    ];
    const countSuffix = response?.model_counts_capped ? "+" : "";
    // A selected type stays listed without results, so it can be cleared.
    const typeFilters = enabledSearchTypes.filter(
      (type) => availableModels.includes(type) || value?.includes(type),
    );
    const countIdPrefix = useId();

    return (
      <SearchFilterPopoverWrapper
        isLoading={isLoading}
        onApply={() => onChange(selectedTypes)}
        w={width}
      >
        <Checkbox.Group
          data-testid="type-filter-checkbox-group"
          w="100%"
          value={selectedTypes}
          // Unjustified type cast. FIXME
          onChange={(value) => setSelectedTypes(value as EnabledSearchModel[])}
        >
          <Stack gap="lg" p="lg" justify="center" align="flex-start">
            {typeFilters.map((model) => {
              const count = modelCounts?.[model];
              const countId = `${countIdPrefix}-${model}-count`;
              return (
                <Checkbox
                  wrapperProps={{
                    "data-testid": "type-filter-checkbox",
                  }}
                  key={model}
                  value={model}
                  aria-label={getTranslatedEntityName(model) ?? undefined}
                  aria-describedby={count != null ? countId : undefined}
                  label={
                    <Group gap="sm" wrap="nowrap">
                      {getTranslatedEntityName(model)}
                      {count != null && (
                        <Text
                          id={countId}
                          c="text-secondary"
                          data-testid="type-count"
                        >
                          {`${count}${countSuffix}`}
                        </Text>
                      )}
                    </Group>
                  }
                />
              );
            })}
          </Stack>
        </Checkbox.Group>
      </SearchFilterPopoverWrapper>
    );
  };
