import { useMemo, useRef } from "react";
import { t } from "ttag";

import { useRegisterShortcut } from "metabase/palette/hooks/useRegisterShortcut";
import { Badge, Button, Icon } from "metabase/ui";
import type Question from "metabase-lib/v1/Question";

import ViewTitleHeaderS from "../../ViewTitleHeader.module.css";

import {
  type FilterBarOpenedTriggeredFrom,
  trackFilterBarOpened,
} from "./analytics";
import { getFilterConditionCount } from "./utils";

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
  const filterCount = useMemo(() => getFilterConditionCount(query), [query]);
  const hasFilters = filterCount > 0;
  const buttonRef = useRef<HTMLButtonElement>(null);

  const getLabel = () => {
    if (isExpanded) {
      return t`Hide filters`;
    }
    return hasFilters ? t`Show filters` : t`Filter`;
  };

  const handleExpand = (triggeredFrom: FilterBarOpenedTriggeredFrom) => {
    trackFilterBarOpened(question, triggeredFrom);
    onExpand();
  };

  const handleToggle = (triggeredFrom: FilterBarOpenedTriggeredFrom) => {
    if (isExpanded) {
      // a click, so that an open formula can ask before it is discarded
      buttonRef.current?.click();
      return;
    }
    trackFilterBarOpened(question, triggeredFrom);
    onToggle();
  };

  useRegisterShortcut([
    {
      id: "query-builder-visualization-open-filter",
      perform: isExpanded ? onFocus : () => handleExpand("keyboard_shortcut"),
    },
    {
      id: "query-builder-toggle-filter-bar",
      perform: () => handleToggle("keyboard_shortcut"),
    },
  ]);

  return (
    <Button
      ref={buttonRef}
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
      onClick={isExpanded ? onCollapse : () => handleExpand("filter_button")}
      data-testid="filters-visibility-control"
      data-expanded={isExpanded}
    >
      {getLabel()}
    </Button>
  );
};
