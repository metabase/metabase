import { c } from "ttag";

import { SourceColorIndicator } from "metabase/common/components/SourceColorIndicator";
import { FilterPickerBody } from "metabase/common/metrics/components/FilterPicker/FilterPickerBody";
import { trackMetricsViewerFilterAdded } from "metabase/metrics-viewer/analytics";
import { getRequiredColumnName } from "metabase/querying/required-filter";
import { Flex, Popover, UnstyledButton } from "metabase/ui";
import type * as Lib from "metabase-lib";
import type * as LibMetric from "metabase-lib/metric";
import type { IconName } from "metabase-types/api";

import { MetricsFilterPillMetricPrefix } from "../MetricsFilterPillMetricPrefix";

import S from "./MissingRequiredFilterPillPopover.module.css";

interface MissingRequiredFilterPillPopoverProps {
  definition: LibMetric.MetricDefinition;
  dimension: LibMetric.DimensionMetadata;
  query: Lib.Query;
  violation: Lib.RequiredFilterViolation;
  colors: string[];
  icon?: IconName;
  metricName?: string;
  metricCount?: number;
  opened: boolean;
  onOpenChange: (opened: boolean) => void;
  onAddFilter: (newFilter: LibMetric.FilterClause) => void;
}

export function MissingRequiredFilterPillPopover({
  definition,
  dimension,
  query,
  violation,
  colors,
  icon,
  metricName,
  metricCount,
  opened,
  onOpenChange,
  onAddFilter,
}: MissingRequiredFilterPillPopoverProps) {
  const columnName = getRequiredColumnName(query, violation);

  const handleSelect = (newFilter: LibMetric.FilterClause) => {
    onAddFilter(newFilter);
    trackMetricsViewerFilterAdded("metric_filter");
    onOpenChange(false);
  };

  return (
    <Popover
      opened={opened}
      position="bottom-start"
      transitionProps={{ duration: 0 }}
      onChange={onOpenChange}
    >
      <Popover.Target>
        <UnstyledButton
          type="button"
          className={S.pill}
          data-testid="metrics-viewer-required-filter-pill"
          onClick={() => onOpenChange(!opened)}
        >
          <SourceColorIndicator colors={colors} fallbackIcon={icon} size={12} />
          <Flex align="center" gap="xxs">
            <MetricsFilterPillMetricPrefix
              metricName={metricName}
              metricCount={metricCount}
            />
            {c("{0} is a column name").t`${columnName} (required)`}
          </Flex>
        </UnstyledButton>
      </Popover.Target>
      <Popover.Dropdown>
        <FilterPickerBody
          definition={definition}
          dimension={dimension}
          isNew
          onSelect={handleSelect}
        />
      </Popover.Dropdown>
    </Popover>
  );
}
