import { useCallback, useMemo } from "react";
import { t } from "ttag";

import { getDimensionIcon } from "metabase/common/utils/columns";
import { useMetricsViewerContext } from "metabase/metrics-viewer/context";
import type { MetricsViewerDimensionBreakoutProjectionConfig } from "metabase/metrics-viewer/types";
import {
  type DimensionFilterValue,
  getDimensionBreakoutLabel,
  getProjectionInfo,
} from "metabase/metrics-viewer/utils";
import { getDefinitionSources } from "metabase/metrics-viewer/utils/definition-sources";
import { findSourceSlot } from "metabase/metrics-viewer/utils/metric-slots";
import { getRequiredFilterViolation } from "metabase/metrics-viewer/utils/required-filter";
import { Box, Button, Flex, Icon } from "metabase/ui";
import type { DimensionMetadata, MetricDefinition } from "metabase-lib/metric";
import type { TemporalUnit } from "metabase-types/api";

import S from "../../CenterControls.module.css";
import {
  hasBinningControls,
  hasBucketControls,
  hasCenterControls,
  hasFilterControls,
} from "../../utils";

import { BinningButton } from "./BinningButton";
import { BucketButton } from "./BucketButton";
import { ColumnLabelOptions } from "./ColumnLabelOptions";
import { DimensionFilterButton } from "./DimensionFilterButton";

type ControlsContentProps = {
  definition: MetricDefinition;
  allFilterDimensions?: DimensionMetadata[];
  canToggleColumnLabels?: boolean;
  setIsXAxisPopoverOpen: (opened: boolean) => void;
  variant: "inline" | "floating";
};

export function ControlsContent(props: ControlsContentProps) {
  const {
    allFilterDimensions,
    canToggleColumnLabels,
    definition,
    setIsXAxisPopoverOpen,
    variant,
  } = props;
  const {
    activeDimensionBreakout: dimensionBreakout,
    availableDimensions,
    definitions,
    formulaEntities,
    metricSlots,
    modifiedDefinitionsBySlotIndex,
    sourceOrder,
    openSidebar,
    updateActiveDimensionBreakout,
  } = useMetricsViewerContext();
  const projectionInfo = useMemo(
    () => getProjectionInfo(definition),
    [definition],
  );

  const hasSharedDimensions = availableDimensions.shared.length > 0;
  const hasAnySourceDimensions = sourceOrder.some(
    (sourceId) => (availableDimensions.bySource[sourceId]?.length ?? 0) > 0,
  );
  const hasAvailableDimensions = hasSharedDimensions || hasAnySourceDimensions;
  const columnPickerIcon = projectionInfo.projectionDimension
    ? getDimensionIcon(projectionInfo.projectionDimension)
    : undefined;

  const handleOpenSidebar = () => {
    setIsXAxisPopoverOpen(false);
    openSidebar();
  };

  const updateProjectionConfig = useCallback(
    (updates: Partial<MetricsViewerDimensionBreakoutProjectionConfig>) => {
      updateActiveDimensionBreakout((prev) => ({
        ...prev,
        projectionConfig: {
          ...prev?.projectionConfig,
          ...updates,
        },
      }));
    },
    [updateActiveDimensionBreakout],
  );

  const handleDimensionFilterChange = useCallback(
    (value: DimensionFilterValue | undefined) => {
      updateProjectionConfig({ dimensionFilter: value });
    },
    [updateProjectionConfig],
  );

  const handleTemporalUnitChange = useCallback(
    (unit: TemporalUnit | undefined) => {
      updateProjectionConfig({ temporalUnit: unit });
    },
    [updateProjectionConfig],
  );

  const handleBinningChange = useCallback(
    (binningStrategy: string | undefined) => {
      updateProjectionConfig({ binningStrategy });
    },
    [updateProjectionConfig],
  );

  const columnPickerLabel =
    (dimensionBreakout
      ? getDimensionBreakoutLabel(dimensionBreakout, definitions, metricSlots)
      : null) ?? t`Select column`;
  const dimensionFilter = dimensionBreakout?.projectionConfig.dimensionFilter;
  const canClearDimensionFilter = useMemo(() => {
    if (!dimensionFilter) {
      return true;
    }
    return !getDefinitionSources(formulaEntities, definitions).some(
      (source) => {
        const slot = findSourceSlot(metricSlots, source);
        const modifiedDefinition =
          slot && modifiedDefinitionsBySlotIndex.get(slot.slotIndex);
        return (
          modifiedDefinition !== undefined &&
          getRequiredFilterViolation(modifiedDefinition) === null &&
          getRequiredFilterViolation(source.definition) !== null
        );
      },
    );
  }, [
    dimensionFilter,
    formulaEntities,
    definitions,
    metricSlots,
    modifiedDefinitionsBySlotIndex,
  ]);

  return (
    <Box className={S.centerControlsContent}>
      {hasCenterControls(projectionInfo) && (
        <Flex className={S.centerControls} align="center">
          {hasFilterControls(projectionInfo) &&
            projectionInfo.filterDimension && (
              <>
                {hasAvailableDimensions && (
                  <Box className={S.controlSection}>
                    <Button
                      className={S.controlButton}
                      justify="space-between"
                      aria-label={t`Change column`}
                      variant="subtle"
                      color="neutral"
                      leftSection={
                        columnPickerIcon ? (
                          <Icon
                            c="core-brand"
                            name={columnPickerIcon}
                            size={16}
                          />
                        ) : undefined
                      }
                      onClick={handleOpenSidebar}
                    >
                      {columnPickerLabel}
                    </Button>
                  </Box>
                )}
                <Box className={S.controlSection}>
                  <DimensionFilterButton
                    definition={definition}
                    filterDimension={projectionInfo.filterDimension}
                    dimensionFilter={dimensionFilter}
                    allFilterDimensions={allFilterDimensions}
                    allowClear={canClearDimensionFilter}
                    onChange={handleDimensionFilterChange}
                  />
                </Box>
              </>
            )}
          {hasBucketControls(projectionInfo) &&
            projectionInfo.projectionDimension && (
              <Box className={S.controlSection}>
                <BucketButton
                  definition={definition}
                  dimension={projectionInfo.projectionDimension}
                  projection={projectionInfo.projection!}
                  onChange={handleTemporalUnitChange}
                />
              </Box>
            )}
          {hasBinningControls(projectionInfo) &&
            projectionInfo.projectionDimension && (
              <Box className={S.controlSection}>
                <BinningButton
                  definition={definition}
                  dimension={projectionInfo.projectionDimension}
                  projection={projectionInfo.projection!}
                  onBinningChange={handleBinningChange}
                />
              </Box>
            )}
        </Flex>
      )}
      {canToggleColumnLabels && <ColumnLabelOptions variant={variant} />}
    </Box>
  );
}
