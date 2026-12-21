import { useMemo } from "react";
import { t } from "ttag";

import { useRegisterShortcut } from "metabase/palette/hooks/useRegisterShortcut";
import { getFilterItems } from "metabase/querying/filters/components/FilterPanel/utils";
import { Badge, Button, Icon } from "metabase/ui";
import type Question from "metabase-lib/v1/Question";

import ViewTitleHeaderS from "../../ViewTitleHeader.module.css";

type FilterBarButtonProps = {
  question: Question;
  isExpanded: boolean;
  onExpand: () => void;
  onCollapse: () => void;
  onToggle: () => void;
  onFocus: () => void;
};

export const FilterBarButton = ({
  question,
  isExpanded,
  onExpand,
  onCollapse,
  onToggle,
  onFocus,
}: FilterBarButtonProps) => {
  const query = question.query();
  const filterCount = useMemo(() => getFilterItems(query).length, [query]);
  const hasFilters = filterCount > 0;

  const getLabel = () => {
    if (isExpanded) {
      return t`Hide filters`;
    }
    return hasFilters ? t`Show filters` : t`Filter`;
  };

  useRegisterShortcut([
    {
      id: "query-builder-visualization-open-filter",
      perform: isExpanded ? onFocus : onExpand,
    },
    {
      id: "query-builder-toggle-filter-bar",
      perform: onToggle,
    },
  ]);

  return (
    <Button
      classNames={{
        root: ViewTitleHeaderS.ActionButtonRoot,
        label: ViewTitleHeaderS.ActionButtonLabel,
        section: ViewTitleHeaderS.ActionButtonSection,
      }}
      leftSection={<Icon name="filter" />}
      rightSection={
        hasFilters && (
          <Badge
            size="xs"
            variant="filled"
            color="neutral"
            bg={isExpanded ? "core-filter-strong" : undefined}
            c={isExpanded ? "text-primary-inverse" : undefined}
            style={{ cursor: "inherit" }}
          >
            {filterCount}
          </Badge>
        )
      }
      onClick={isExpanded ? onCollapse : onExpand}
      data-testid="filters-visibility-control"
      data-expanded={isExpanded}
    >
      {getLabel()}
    </Button>
  );
};
