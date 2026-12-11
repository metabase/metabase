import { useElementSize } from "@mantine/hooks";
import cx from "classnames";
import {
  type ComponentProps,
  type ComponentType,
  useCallback,
  useMemo,
  useRef,
} from "react";
import { t } from "ttag";
import _ from "underscore";

import CS from "metabase/css/core/index.css";
import { useSelector } from "metabase/redux";
import { getFont } from "metabase/styled-components/selectors";
import { Box, Flex, Stack, Text } from "metabase/ui";
import { isQuestionCard } from "metabase/utils/dashboard";
import type Visualization from "metabase/visualizations/components/Visualization/Visualization";
import { VisualizationHeader } from "metabase/visualizations/components/Visualization/VisualizationHeader";
import { LegendLayout } from "metabase/visualizations/components/legend/LegendLayout";
import { useBrowserRenderingContext } from "metabase/visualizations/hooks/use-browser-rendering-context";
import { SAVING_DOM_IMAGE_SCROLL_ATTRIBUTE } from "metabase/visualizations/lib/save-chart-image";
import type { ClickObject } from "metabase/visualizations/types";
import { type SmallMultiple, getCardKey } from "metabase/viz-core";
import type { DatasetColumn, SeriesCard } from "metabase-types/api";

import S from "./SmallMultiplesVisualization.module.css";
import {
  type SmallMultiplesCharts,
  getSharedLegendItems,
  withGroupDimension,
} from "./utils";

type VisualizationProps = ComponentProps<typeof Visualization>;

type SmallMultiplesVisualizationProps = VisualizationProps & {
  smallMultiples: SmallMultiplesCharts;
  chartComponent: ComponentType<VisualizationProps>;
};

// A `Visualization` per group. Drawing the groups inside one `Visualization`
// would let the shared legend highlight and drill.
export const SmallMultiplesVisualization = ({
  smallMultiples: { charts, groupCount, column, rawSeries, series, settings },
  chartComponent,
  className,
  style,
  ...props
}: SmallMultiplesVisualizationProps) => {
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
    onUpdateWarnings,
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

  const chartCount = charts.length;
  const warningsByChart = useRef(new Map<number, string[]>());
  const handleUpdateChartWarnings = useCallback(
    (chartIndex: number, warnings: string[]) => {
      warningsByChart.current.set(chartIndex, warnings);
      onUpdateWarnings?.(
        _.uniq(
          [...warningsByChart.current]
            .filter(([index]) => index < chartCount)
            .flatMap(([, chartWarnings]) => chartWarnings),
        ),
      );
    },
    [chartCount, onUpdateWarnings],
  );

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
      <VisualizationHeader
        hasCaption={showTitle === true}
        cardLevelFilters={cardLevelFilters}
        width={width}
        height={height}
        series={series}
        settings={settings}
        icon={headerIcon}
        actionButtons={actionButtons}
        hasInfoTooltip={!isDashboard || !isEditing}
        titleMenuItems={titleMenuItems}
        getHref={getHref}
        onChangeCardAndRun={onChangeCardAndRun ? handleSelectTitle : null}
      />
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
                  chartComponent={chartComponent}
                  column={column}
                  settings={settings}
                  index={index}
                  onUpdateChartWarnings={handleUpdateChartWarnings}
                />
              ))}
              {groupCount > charts.length && (
                <Text className={S.note} c="text-secondary" ta="center" pb="sm">
                  {t`Showing the first ${charts.length} of ${groupCount} groups`}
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
  chartComponent: ComponentType<VisualizationProps>;
  column: DatasetColumn;
  index: number;
  onUpdateChartWarnings: (index: number, warnings: string[]) => void;
};

const SmallMultiplesChart = ({
  chart: { label, value, series },
  chartComponent: Chart,
  column,
  index,
  transformClickObject,
  onUpdateChartWarnings,
  onVisualizationRendered,
  ...props
}: SmallMultiplesChartProps) => {
  const handleTransformClickObject = useCallback(
    (clicked: ClickObject) => {
      const groupClicked = withGroupDimension(clicked, column, value);
      return transformClickObject
        ? transformClickObject(groupClicked)
        : groupClicked;
    },
    [transformClickObject, column, value],
  );
  const handleUpdateWarnings = useCallback(
    (warnings: string[]) => onUpdateChartWarnings(index, warnings),
    [index, onUpdateChartWarnings],
  );

  return (
    <Stack className={S.chart} gap="xs" data-testid="small-multiples-chart">
      <Text className={S.label} fw="bold">
        {label}
      </Text>
      <Box flex={1} mih={0} pos="relative">
        {/* TODO: give the charts one y-axis scale, so the groups compare by height. */}
        <Chart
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
          onUpdateWarnings={handleUpdateWarnings}
          onVisualizationRendered={
            index === 0 ? onVisualizationRendered : undefined
          }
        />
      </Box>
    </Stack>
  );
};
