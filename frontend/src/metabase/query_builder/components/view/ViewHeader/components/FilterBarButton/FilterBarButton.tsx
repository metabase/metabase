import { useEffect, useMemo, useRef } from "react";
import { usePrevious } from "react-use";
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
  const wasExpanded = usePrevious(isExpanded);

  useEffect(() => {
    // hiding the bar after a discard dialog unmounts what had the focus, so the button takes it
    const isFocusLost = document.activeElement === document.body;
    if (wasExpanded && !isExpanded && isFocusLost) {
      buttonRef.current?.focus();
    }
  }, [isExpanded, wasExpanded]);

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
      onCollapse();
    } else {
      trackFilterBarOpened(question, triggeredFrom);
      onToggle();
    }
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
      // the bar asks itself before hiding discards a formula, so the formula's dialog ignores this click
      data-ignore-editor-clicks="true"
    >
      {getLabel()}
    </Button>
  );
};
