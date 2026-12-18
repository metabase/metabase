import { useId, useMemo, useState } from "react";
import { t } from "ttag";

import { useSearchQuery } from "metabase/api";
import { filterEnabledSearchTypes } from "metabase/common/search";
import { enabledSearchTypes } from "metabase/common/search/constants";
import type { SearchFilterDropdown } from "metabase/common/search/types";
import { getTranslatedEntityName } from "metabase/common/utils/model-names";
import { useLocation } from "metabase/router";
import { SearchFilterPopoverWrapper } from "metabase/search/components/SearchFilterPopoverWrapper";
import { getTypesQuery } from "metabase/search/search-app-query";
import { Checkbox, Group, Stack, Text } from "metabase/ui";
import type { EnabledSearchModel } from "metabase-types/api";

export const TypeFilterContent: SearchFilterDropdown<"type">["ContentComponent"] =
  ({ value, onChange, width }) => {
    const location = useLocation();
    const query = useMemo(() => getTypesQuery(location), [location]);
    const { currentData: response, error, isFetching } = useSearchQuery(query);

    const [selectedTypes, setSelectedTypes] = useState<EnabledSearchModel[]>(
      value ?? [],
    );
    // When the applied types change while the popover is open, as on browser Back, drop the unapplied selection.
    // Compared as a set, since the parent can pass a new array on every render, in URL order.
    const valueKey = JSON.stringify([
      location.search,
      [...(value ?? [])].sort(),
    ]);
    const [appliedKey, setAppliedKey] = useState(valueKey);
    if (valueKey !== appliedKey) {
      setAppliedKey(valueKey);
      setSelectedTypes(value ?? []);
    }

    const modelCounts = response?.model_counts;
    const capped = response?.total_capped;
    const typeFilters = enabledSearchTypes.filter(
      (type) =>
        modelCounts?.[type] != null ||
        response?.available_models?.includes(type) ||
        value?.includes(type),
    );
    const countIdPrefix = useId();

    return (
      <SearchFilterPopoverWrapper
        isLoading={isFetching && !response}
        onApply={() => onChange(selectedTypes)}
        w={width}
      >
        <Checkbox.Group
          data-testid="type-filter-checkbox-group"
          w="100%"
          value={selectedTypes}
          onChange={(value) =>
            setSelectedTypes(filterEnabledSearchTypes(value))
          }
        >
          <Stack gap="lg" p="lg" justify="center" align="flex-start">
            {error != null ? (
              <Text c="text-secondary">{t`Couldn't load the types.`}</Text>
            ) : typeFilters.length === 0 && !isFetching ? (
              <Text c="text-secondary">{t`No types match this search.`}</Text>
            ) : null}
            {typeFilters.map((model) => {
              // A selected type competes with other types for the shared cap, unlike on the page.
              const count =
                capped && value?.includes(model)
                  ? undefined
                  : modelCounts?.[model];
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
                          {`${count}${capped ? "+" : ""}`}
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
