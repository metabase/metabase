import { useElementSize } from "@mantine/hooks";
import cx from "classnames";
import { type ComponentProps, useCallback, useMemo } from "react";

import CS from "metabase/css/core/index.css";
import { useSelector } from "metabase/redux";
import { getFont } from "metabase/styled-components/selectors";
import { Box, Flex, Stack, Text } from "metabase/ui";
import { isQuestionCard } from "metabase/utils/dashboard";
import ChartCaption from "metabase/visualizations/components/ChartCaption";
import { getScalarSizeTier } from "metabase/visualizations/components/ScalarValue/sizing";
import Visualization from "metabase/visualizations/components/Visualization";
import { LegendLayout } from "metabase/visualizations/components/legend/LegendLayout";
import { useBrowserRenderingContext } from "metabase/visualizations/hooks/use-browser-rendering-context";
import { SAVING_DOM_IMAGE_SCROLL_ATTRIBUTE } from "metabase/visualizations/lib/save-chart-image";
import type { ClickObject } from "metabase/visualizations/types";
import {
  type SmallMultiple,
  getCardKey,
  getSharedLegendItems,
  getSmallMultiplesNote,
} from "metabase/viz-core";
import type { DatasetColumn, SeriesCard } from "metabase-types/api";

import S from "./SmallMultiplesVisualization.module.css";
import {
  type SmallMultiplesCharts,
  getSmallMultiplesCharts,
  withGroupDimension,
} from "./utils";

type VisualizationProps = ComponentProps<typeof Visualization>;

// This wraps `Visualization` to leave that component untouched, so it repeats
// its title and card-level filters. Drawing the charts inside `Visualization`
// would avoid that, and would let the legend highlight and drill.
export const SmallMultiplesVisualization = (props: VisualizationProps) => {
  const {
    rawSeries,
    settings,
    enableEntityNavigation,
    error,
    replacementContent,
  } = props;
  const charts = useMemo(
    () =>
      getSmallMultiplesCharts({ rawSeries, settings, enableEntityNavigation }),
    [rawSeries, settings, enableEntityNavigation],
  );

  if (charts === null || error != null || replacementContent != null) {
    return <Visualization {...props} />;
  }
  return <SmallMultiplesCharts {...props} charts={charts} />;
};

type SmallMultiplesChartsProps = VisualizationProps & {
  charts: SmallMultiplesCharts;
};

const SmallMultiplesCharts = ({
  charts: { charts, groupCount, column, rawSeries, series, settings },
  className,
  style,
  ...props
}: SmallMultiplesChartsProps) => {
  const {
    actionButtons,
    cardLevelFilters,
    headerIcon,
    titleMenuItems,
    showTitle,
    hideLegend,
    showAllLegendItems,
    isDashboard,
    isEditing,
    isFullscreen,
    getHref,
    onChangeCardAndRun,
  } = props;
  const { ref, width, height } = useElementSize();
  const fontFamily = useSelector(getFont);
  const renderingContext = useBrowserRenderingContext({
    fontFamily,
    isDashboard,
  });
  const legendItems = useMemo(
    () =>
      hideLegend
        ? []
        : getSharedLegendItems({
            rawSeries,
            settings,
            column,
            renderingContext,
            showAllLegendItems,
          }),
    [
      hideLegend,
      rawSeries,
      settings,
      column,
      renderingContext,
      showAllLegendItems,
    ],
  );

  const filtersOffset = getScalarSizeTier(width, height).menuOffset;

  const [{ card }] = rawSeries;
  const handleSelectTitle = useCallback(
    ({ nextCard }: { nextCard: SeriesCard }) => {
      if (isQuestionCard(card)) {
        onChangeCardAndRun?.({ nextCard, previousCard: card });
      }
    },
    [card, onChangeCardAndRun],
  );

  return (
    <Stack
      className={cx(CS.fullHeight, className)}
      style={style}
      gap={0}
      data-testid="small-multiples"
      // The charts below carry the same key. The image of a card is taken
      // from the first element with it, which has to be the whole card.
      data-card-key={getCardKey(card.id)}
    >
      {cardLevelFilters && (
        <Box pos="relative" h={0} flex="0 0 auto">
          <Box
            pos="absolute"
            top={filtersOffset.top}
            left={filtersOffset.right}
            style={{ zIndex: 1 }}
            data-testid="card-level-filters"
          >
            {cardLevelFilters}
          </Box>
        </Box>
      )}
      {showTitle && (
        <Box pt="0.625rem" px="sm" pb="xs" flex="0 0 auto">
          <ChartCaption
            series={series}
            settings={settings}
            icon={headerIcon}
            actionButtons={actionButtons}
            hasInfoTooltip={!isDashboard || !isEditing}
            titleMenuItems={titleMenuItems}
            width={width}
            getHref={getHref}
            onChangeCardAndRun={onChangeCardAndRun ? handleSelectTitle : null}
          />
        </Box>
      )}
      <Flex ref={ref} direction="column" flex={1} mih={0}>
        <LegendLayout
          items={legendItems}
          hasLegend={legendItems.length > 0}
          legendPosition={settings["legend.position"]}
          isReversed={settings["legend.is_reversed"] === true}
          actionButtons={showTitle ? undefined : actionButtons}
          width={width}
          height={height}
          isFullscreen={isFullscreen}
          fontFamily={renderingContext.fontFamily}
          measureText={renderingContext.measureText}
        >
          <Box flex={1} mih={0} pos="relative">
            <Stack
              className={S.charts}
              pos="absolute"
              inset={0}
              gap="md"
              {...{ [SAVING_DOM_IMAGE_SCROLL_ATTRIBUTE]: true }}
            >
              {charts.map((chart, index) => (
                <SmallMultiplesChart
                  key={index}
                  {...props}
                  chart={chart}
                  column={column}
                  settings={settings}
                  isFirst={index === 0}
                />
              ))}
              {groupCount > charts.length && (
                <Text className={S.note} c="text-secondary" ta="center" pb="sm">
                  {getSmallMultiplesNote(charts.length, groupCount)}
                </Text>
              )}
            </Stack>
          </Box>
        </LegendLayout>
      </Flex>
    </Stack>
  );
};

type SmallMultiplesChartProps = VisualizationProps & {
  chart: SmallMultiple;
  column: DatasetColumn;
  isFirst: boolean;
};

const SmallMultiplesChart = ({
  chart: { label, value, series },
  column,
  isFirst,
  transformClickObject,
  onUpdateWarnings,
  onVisualizationRendered,
  ...props
}: SmallMultiplesChartProps) => {
  const handleTransformClickObject = useCallback(
    (clicked: ClickObject) =>
      withGroupDimension(
        transformClickObject ? transformClickObject(clicked) : clicked,
        column,
        value,
      ),
    [transformClickObject, column, value],
  );

  return (
    <Stack className={S.chart} gap="xs" data-testid="small-multiples-chart">
      <Text fw="bold" px="md">
        {label}
      </Text>
      <Box flex={1} mih={0} pos="relative">
        {/* TODO: give the charts one y-axis scale, so the groups compare by height. */}
        <Visualization
          {...props}
          rawSeries={series}
          showTitle={false}
          hideLegend
          canToggleSeriesVisibility={false}
          actionButtons={undefined}
          headerIcon={undefined}
          titleMenuItems={undefined}
          cardLevelFilters={undefined}
          // Each chart hides its axis labels by its own size, not the card's.
          gridSize={undefined}
          gridUnit={undefined}
          transformClickObject={handleTransformClickObject}
          onUpdateWarnings={isFirst ? onUpdateWarnings : undefined}
          onVisualizationRendered={
            isFirst ? onVisualizationRendered : undefined
          }
        />
      </Box>
    </Stack>
  );
};
