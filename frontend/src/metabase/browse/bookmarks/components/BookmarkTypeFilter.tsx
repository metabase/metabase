import { useState } from "react";
import { t } from "ttag";

import {
  FilterPill,
  FilterSection,
  ListFilterPopover,
} from "metabase/common/components/ListFilterPopover";
import { modelIconMap } from "metabase/common/utils/icon";
import { getTranslatedEntityName } from "metabase/common/utils/model-names";

import { BOOKMARKED_ITEM_MODELS } from "../constants";
import type { BookmarkedItemModel } from "../types";

interface BookmarkTypeFilterProps {
  value: BookmarkedItemModel | null;
  onChange: (model: BookmarkedItemModel | null) => void;
}

export function BookmarkTypeFilter({
  value,
  onChange,
}: BookmarkTypeFilterProps) {
  const [draft, setDraft] = useState(value);

  return (
    <ListFilterPopover
      hasActiveFilters={value !== null}
      onOpen={() => setDraft(value)}
      onApply={() => onChange(draft)}
      onClear={() => onChange(null)}
    >
      <FilterSection label={t`Type`}>
        {BOOKMARKED_ITEM_MODELS.map((model) => (
          <FilterPill
            key={model}
            icon={modelIconMap[model]}
            label={getTranslatedEntityName(model) ?? model}
            selected={draft === model}
            onClick={() => setDraft(draft === model ? null : model)}
          />
        ))}
      </FilterSection>
    </ListFilterPopover>
  );
}
