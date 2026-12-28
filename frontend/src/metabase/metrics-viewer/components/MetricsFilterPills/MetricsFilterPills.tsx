import { useCallback, useMemo } from "react";

import { Group } from "metabase/ui";
import type { MetricDefinition } from "metabase-lib/metric";
import * as LibMetric from "metabase-lib/metric";
import type { IconName } from "metabase-types/api";

import type { SourceColorMap } from "../../types/viewer-state";
import { isExpressionEntry } from "../../types/viewer-state";
import type { DefinitionSource } from "../../utils/definition-sources";
import {
  getDefinitionSourceIcon,
  getDefinitionSourceName,
} from "../../utils/definition-sources";
import {
  type ActionableMissingRequiredFilter,
  isLockedRequiredFilter,
} from "../../utils/required-filter";

import { MetricsFilterPillPopover } from "./MetricsFilterPillPopover";
import { MetricsSegmentFilterPillPopover } from "./MetricsSegmentFilterPillPopover";
import { MissingRequiredFilterPillPopover } from "./MissingRequiredFilterPillPopover";

interface MetricsFilterPillsProps {
  definitionSources: DefinitionSource[];
  sourceColors: SourceColorMap;
  showAppliedFilters?: boolean;
  missingRequiredFilters?: ActionableMissingRequiredFilter[];
  openRequiredFilterSourceIndex?: number | null;
  onOpenRequiredFilterChange?: (sourceIndex: number | null) => void;
  onRequiredFilterAdded?: () => void;
  onSourceDefinitionChange: (
    source: DefinitionSource,
    definition: MetricDefinition,
  ) => void;
}

type FlattenedFilter = {
  source: DefinitionSource;
  filter: LibMetric.FilterClause;
  colors: string[];
  icon?: IconName;
  key: string;
  metricName?: string;
  metricCount?: number;
  isSegment: boolean;
  isLocked: boolean;
  segmentName?: string;
};

export function MetricsFilterPills({
  definitionSources,
  sourceColors,
  showAppliedFilters = true,
  missingRequiredFilters = [],
  openRequiredFilterSourceIndex = null,
  onOpenRequiredFilterChange,
  onRequiredFilterAdded,
  onSourceDefinitionChange,
}: MetricsFilterPillsProps) {
  const flatFilters = useMemo(
    () => getFlatFilters(definitionSources, sourceColors),
    [definitionSources, sourceColors],
  );

  const handleAdd = (
    source: DefinitionSource,
    newFilter: LibMetric.FilterClause,
  ) => {
    onRequiredFilterAdded?.();
    onSourceDefinitionChange(
      source,
      LibMetric.filter(source.definition, newFilter),
    );
  };

  const handleUpdate = useCallback(
    (
      source: DefinitionSource,
      oldFilter: LibMetric.FilterClause,
      newFilter: LibMetric.FilterClause,
    ) => {
      const newDef = LibMetric.replaceClause(
        source.definition,
        oldFilter,
        newFilter,
      );
      onSourceDefinitionChange(source, newDef);
    },
    [onSourceDefinitionChange],
  );

  const handleRemove = useCallback(
    (source: DefinitionSource, filter: LibMetric.FilterClause) => {
      const newDef = LibMetric.removeClause(source.definition, filter);
      onSourceDefinitionChange(source, newDef);
    },
    [onSourceDefinitionChange],
  );

  const visibleAppliedFilters = showAppliedFilters ? flatFilters : [];

  if (
    visibleAppliedFilters.length === 0 &&
    missingRequiredFilters.length === 0
  ) {
    return null;
  }

  return (
    <Group gap="sm">
      {missingRequiredFilters.map(({ source, dimension, query, violation }) => {
        const meta = getSourcePillMeta(source, sourceColors);
        return (
          <MissingRequiredFilterPillPopover
            key={`required-${source.index}`}
            definition={source.definition}
            dimension={dimension}
            query={query}
            violation={violation}
            colors={meta.colors}
            icon={meta.icon}
            metricName={meta.metricName}
            metricCount={meta.metricCount}
            opened={openRequiredFilterSourceIndex === source.index}
            onOpenChange={(opened) =>
              onOpenRequiredFilterChange?.(opened ? source.index : null)
            }
            onAddFilter={(newFilter) => handleAdd(source, newFilter)}
          />
        );
      })}
      {visibleAppliedFilters.map((item) =>
        item.isSegment ? (
          <MetricsSegmentFilterPillPopover
            key={item.key}
            definitionSource={item.source}
            oldFilter={item.filter}
            colors={item.colors}
            metricColors={sourceColors}
            metricName={item.metricName}
            metricCount={item.metricCount}
            segmentName={item.segmentName}
            onSourceDefinitionChange={onSourceDefinitionChange}
            onRemove={() => handleRemove(item.source, item.filter)}
          />
        ) : (
          <MetricsFilterPillPopover
            key={item.key}
            definition={item.source.definition}
            filter={item.filter}
            colors={item.colors}
            icon={item.icon}
            metricName={item.metricName}
            metricCount={item.metricCount}
            onUpdate={(newFilter) =>
              handleUpdate(item.source, item.filter, newFilter)
            }
            onRemove={
              item.isLocked
                ? undefined
                : () => handleRemove(item.source, item.filter)
            }
          />
        ),
      )}
    </Group>
  );
}

function getSourcePillMeta(
  source: DefinitionSource,
  sourceColors: SourceColorMap,
) {
  const colors = sourceColors[source.entityIndex] ?? [
    "var(--mb-color-text-primary)",
  ];
  const icon = getDefinitionSourceIcon(source);
  const shouldDisplayMetricName =
    isExpressionEntry(source.entity) &&
    source.entity.tokens.filter((token) => token.type === "metric").length > 1;
  return {
    colors,
    icon,
    metricName: shouldDisplayMetricName
      ? getDefinitionSourceName(source)
      : undefined,
    metricCount: source.token?.occurrenceCount,
  };
}

function getFlatFilters(
  sources: DefinitionSource[],
  sourceColors: SourceColorMap,
): FlattenedFilter[] {
  return sources.flatMap((source) => {
    const meta = getSourcePillMeta(source, sourceColors);
    return LibMetric.filters(source.definition).map((filter, filterIndex) => {
      const isSegment = LibMetric.isSegmentFilter(filter);
      let segmentName: string | undefined;
      if (isSegment) {
        const segmentMetadata = LibMetric.segmentMetadataForFilter(
          source.definition,
          filter,
        );
        if (segmentMetadata) {
          segmentName = LibMetric.displayInfo(
            source.definition,
            segmentMetadata,
          ).displayName;
        }
      }
      return {
        source,
        filter,
        ...meta,
        key: `${source.index}-${filterIndex}`,
        isSegment,
        isLocked:
          !isSegment && isLockedRequiredFilter(source.definition, filter),
        segmentName,
      };
    });
  });
}
