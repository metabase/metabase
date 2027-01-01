import { useState } from "react";
import { t } from "ttag";

import {
  FilterPill,
  FilterSection,
  ListFilterPopover,
} from "metabase/common/components/ListFilterPopover";

import { QUALITY_CHECK_STATUSES, QUALITY_CHECK_TYPES } from "../constants";
import type { QualityCheckFilters } from "../types";
import { getCheckStatusLabel, getCheckTypeLabel } from "../utils";

export const NO_FILTERS: QualityCheckFilters = { statuses: [], types: [] };

type QualityCheckFilterPopoverProps = {
  filters: QualityCheckFilters;
  onChange: (filters: QualityCheckFilters) => void;
};

export function QualityCheckFilterPopover({
  filters,
  onChange,
}: QualityCheckFilterPopoverProps) {
  const [draft, setDraft] = useState(filters);
  const hasActiveFilters =
    filters.statuses.length > 0 || filters.types.length > 0;

  return (
    <ListFilterPopover
      hasActiveFilters={hasActiveFilters}
      onOpen={() => setDraft(filters)}
      onApply={() => onChange(draft)}
      onClear={() => onChange(NO_FILTERS)}
    >
      <FilterSection label={t`Last result`}>
        {QUALITY_CHECK_STATUSES.map((status) => (
          <FilterPill
            key={status}
            label={getCheckStatusLabel(status)}
            selected={draft.statuses.includes(status)}
            onClick={() =>
              setDraft({ ...draft, statuses: toggle(draft.statuses, status) })
            }
          />
        ))}
      </FilterSection>
      <FilterSection label={t`Type`}>
        {QUALITY_CHECK_TYPES.map((type) => (
          <FilterPill
            key={type}
            label={getCheckTypeLabel(type)}
            selected={draft.types.includes(type)}
            onClick={() =>
              setDraft({ ...draft, types: toggle(draft.types, type) })
            }
          />
        ))}
      </FilterSection>
    </ListFilterPopover>
  );
}

function toggle<T>(values: T[], value: T): T[] {
  return values.includes(value)
    ? values.filter((other) => other !== value)
    : [...values, value];
}
