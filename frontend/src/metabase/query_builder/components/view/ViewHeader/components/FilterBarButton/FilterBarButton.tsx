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
};

export const FilterBarButton = ({
  question,
  isExpanded,
  onExpand,
  onCollapse,
}: FilterBarButtonProps) => {
  const query = question.query();
  const filterCount = useMemo(() => getFilterItems(query).length, [query]);
  const hasFilters = filterCount > 0;

  const getLabel = () => {
    if (!hasFilters) {
      return t`Filter`;
    }
    return isExpanded ? t`Hide filters` : t`Show filters`;
  };

  useRegisterShortcut([
    {
      id: "query-builder-visualization-open-filter",
      perform: onExpand,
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
      onClick={hasFilters && isExpanded ? onCollapse : onExpand}
      data-testid="filters-visibility-control"
      data-expanded={isExpanded}
    >
      {getLabel()}
    </Button>
  );
};
