import { useCallback, useMemo, useState } from "react";
import { t } from "ttag";

import {
  trackMetricsViewerMetricAdded,
  trackMetricsViewerMetricRemoved,
} from "metabase/metrics-viewer/analytics";
import { useMetricsViewerContext } from "metabase/metrics-viewer/context";
import { Box, Button, Flex, Icon, Stack, Text, Tooltip } from "metabase/ui";
import type { MetricDefinition } from "metabase-lib/metric";
import * as LibMetric from "metabase-lib/metric";

import type { SelectedMetric } from "../../types/viewer-state";
import type { DefinitionSource } from "../../utils/definition-sources";
import {
  applyDefinitionToFormulaEntities,
  getDefinitionSources,
} from "../../utils/definition-sources";
import {
  type ActionableMissingRequiredFilter,
  getMissingRequiredFilters,
} from "../../utils/required-filter";
import { FilterPopover } from "../FilterPopover";
import { MetricSearchInput as MetricSearch } from "../MetricSearch";
import { MetricsFilterPills } from "../MetricsFilterPills";

import S from "./MetricSearchPanel.module.css";

export function MetricSearchPanel() {
  const {
    definitions,
    formulaEntities,
    activeDimensionBreakout,
    metricSlots,
    modifiedDefinitionsBySlotIndex,
    selectedMetrics,
    sourceColors: metricColors,
    openRequiredFilterSourceIndex,
    setOpenRequiredFilterSourceIndex,
    setFormulaEntities: onFormulaEntitiesChange,
    addMetric,
    removeMetric,
    swapMetric: onSwapMetric,
    setBreakoutDimension: onSetBreakout,
  } = useMetricsViewerContext();
  const [isFilterPillsExpanded, setIsFilterPillsExpanded] = useState(true);

  const onAddMetric = useCallback(
    (metric: SelectedMetric) => {
      addMetric(metric);
      trackMetricsViewerMetricAdded(metric.id, metric.sourceType);
    },
    [addMetric],
  );

  const onRemoveMetric = useCallback(
    (metricId: number, sourceType: "metric" | "measure") => {
      removeMetric(metricId, sourceType);
      trackMetricsViewerMetricRemoved(metricId, sourceType);
    },
    [removeMetric],
  );

  const definitionSources = useMemo(
    () => getDefinitionSources(formulaEntities, definitions),
    [formulaEntities, definitions],
  );

  const filterCount = useMemo(
    () =>
      definitionSources.reduce(
        (count, source) => count + LibMetric.filters(source.definition).length,
        0,
      ),
    [definitionSources],
  );

  const handleSourceDefinitionChange = useCallback(
    (source: DefinitionSource, newDefinition: MetricDefinition) => {
      onFormulaEntitiesChange(
        applyDefinitionToFormulaEntities(
          formulaEntities,
          source,
          newDefinition,
        ),
      );
    },
    [formulaEntities, onFormulaEntitiesChange],
  );

  const missingRequiredFilters = useMemo(
    () =>
      getMissingRequiredFilters(
        definitionSources,
        metricSlots,
        modifiedDefinitionsBySlotIndex,
      ).filter(
        (item): item is ActionableMissingRequiredFilter =>
          item.dimension !== null,
      ),
    [definitionSources, metricSlots, modifiedDefinitionsBySlotIndex],
  );

  const hasDefinitions = definitionSources.length > 0;
  const hasFilters = filterCount > 0;
  const hasMissingRequiredFilters = missingRequiredFilters.length > 0;
  const showFilterPills =
    (hasFilters && isFilterPillsExpanded) || hasMissingRequiredFilters;
  const toggleLabel = isFilterPillsExpanded ? t`Hide filters` : t`Show filters`;

  return (
    <Stack gap="lg">
      <Flex align="center" justify="space-between" mih="1.875rem">
        <Text fw={700} size="lg" component="h1">
          {t`Explore`}
        </Text>
        {hasDefinitions && (
          <FilterPopover
            definitionSources={definitionSources}
            metricColors={metricColors}
            onSourceDefinitionChange={handleSourceDefinitionChange}
          >
            <Button.Group>
              <Button
                variant="light"
                color="filter"
                leftSection={
                  <Icon
                    name={hasFilters ? "filter_plus" : "filter"}
                    size={16}
                  />
                }
              >
                {t`Filter`}
              </Button>
              {hasFilters && (
                <Tooltip label={toggleLabel}>
                  <Button
                    variant="light"
                    color="filter"
                    aria-label={toggleLabel}
                    onClick={(event) => {
                      event.stopPropagation();
                      setIsFilterPillsExpanded((prev) => !prev);
                    }}
                  >
                    {filterCount}
                  </Button>
                </Tooltip>
              )}
            </Button.Group>
          </FilterPopover>
        )}
      </Flex>
      <Box className={S.container}>
        <Box>
          <MetricSearch
            definitions={definitions}
            formulaEntities={formulaEntities}
            activeDimensionBreakout={activeDimensionBreakout}
            onFormulaEntitiesChange={onFormulaEntitiesChange}
            selectedMetrics={selectedMetrics}
            metricColors={metricColors}
            onAddMetric={onAddMetric}
            onRemoveMetric={onRemoveMetric}
            onSwapMetric={onSwapMetric}
            onSetBreakout={onSetBreakout}
          />
        </Box>
        {showFilterPills && (
          <Box
            className={S.filterPillsSection}
            px="sm"
            py="xxs"
            bg="background_page-filter"
          >
            <MetricsFilterPills
              definitionSources={definitionSources}
              sourceColors={metricColors}
              showAppliedFilters={isFilterPillsExpanded}
              missingRequiredFilters={missingRequiredFilters}
              openRequiredFilterSourceIndex={openRequiredFilterSourceIndex}
              onOpenRequiredFilterChange={setOpenRequiredFilterSourceIndex}
              onRequiredFilterAdded={() => setIsFilterPillsExpanded(true)}
              onSourceDefinitionChange={handleSourceDefinitionChange}
            />
          </Box>
        )}
      </Box>
    </Stack>
  );
}
