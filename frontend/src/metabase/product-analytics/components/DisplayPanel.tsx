import Color from "color";
import { useCallback, useMemo } from "react";
import { t } from "ttag";

import { Flex, Text } from "metabase/ui";
import { color } from "metabase/ui/colors";
import type { MetabaseAccentColorKey } from "metabase/ui/colors/types";
import {
  BaseChartSettings,
  useChartSettingsState,
  useSettingsWidgets,
} from "metabase/visualizations/components/ChartSettings";
import { ChartSettingColorPicker } from "metabase/visualizations/components/settings/ChartSettingColorPicker";
import { type Widget, isAccentColorName } from "metabase/viz-core";
import type { RawSeries, VisualizationSettings } from "metabase-types/api";

import type { ColorSlot } from "../analyses/types";
import {
  type AnalysisChartSettings,
  getDisplaySettings,
} from "../display-settings";

import { SidePanel } from "./SidePanel";

const MAX_WIDTH = 480;

export type DisplayPanelChart = {
  /** The chart's result, or the last one while the analysis reruns. */
  series: RawSeries;
  /** The settings the chart is drawn with. */
  settings: VisualizationSettings;
  analysisSettings: AnalysisChartSettings;
  /** The colors the analysis lets the user pick, listed first. */
  colorSlots: ColorSlot[];
};

type DisplayPanelProps = {
  /** `null` until the chart has a result. */
  chart: DisplayPanelChart | null;
  /** Gets only the display settings the user changed. */
  onChangeSettings: (displaySettings: VisualizationSettings) => void;
  onChangeColor: (key: string, colorName: MetabaseAccentColorKey) => void;
  onClose: () => void;
};

/**
 * The chart's own "Display" settings, as in the query builder's chart settings
 * sidebar, after the analysis's colors. The analysis owns the chart's data
 * settings, so the other sections aren't offered. Its width can be dragged.
 */
export const DisplayPanel = ({
  chart,
  onChangeSettings,
  onChangeColor,
  onClose,
}: DisplayPanelProps) => (
  <SidePanel
    title={t`Chart settings`}
    resizeEdge="left"
    maxWidth={MAX_WIDTH}
    onClose={onClose}
  >
    <Flex direction="column" flex={1} mih={0}>
      {chart !== null ? (
        <DisplaySettings
          chart={chart}
          onChangeSettings={onChangeSettings}
          onChangeColor={onChangeColor}
        />
      ) : (
        <Text c="text-secondary" px="xl" pt="xl">
          {t`Display options appear once the chart has results.`}
        </Text>
      )}
    </Flex>
  </SidePanel>
);

type DisplaySettingsProps = Pick<
  DisplayPanelProps,
  "onChangeSettings" | "onChangeColor"
> & {
  chart: DisplayPanelChart;
};

const DisplaySettings = ({
  chart: { series, settings, analysisSettings, colorSlots },
  onChangeSettings,
  onChangeColor,
}: DisplaySettingsProps) => {
  const handleChange = useCallback(
    (newSettings: VisualizationSettings) =>
      onChangeSettings(getDisplaySettings(newSettings, analysisSettings)),
    [analysisSettings, onChangeSettings],
  );
  const { chartSettings, handleChangeSettings, transformedSeries } =
    useChartSettingsState({ series, settings, onChange: handleChange });
  const widgets = useSettingsWidgets({
    series,
    transformedSeries,
    handleChangeSettings,
  });
  const displayWidgets = useMemo(() => {
    // Sections are their translated names, as in `useChartSettingsSections`.
    const displaySection = t`Display`;
    // Shaped like the chart's own widgets, so they list and look the same.
    const colorWidgets = colorSlots.map(
      (slot): Widget & { inline: boolean } => ({
        id: `color.${slot.key}`,
        section: displaySection,
        title: slot.label,
        inline: true,
        widget: ChartSettingColorPicker,
        props: {
          // Hex like the picker's own options, so it can mark the current one.
          value: Color(color(slot.colorName)).hex(),
          forwardColorName: true,
          onChange: (_hexValue: string, colorName?: string) => {
            if (colorName !== undefined && isAccentColorName(colorName)) {
              onChangeColor(slot.key, colorName);
            }
          },
        },
      }),
    );
    return [
      ...colorWidgets,
      ...widgets.filter((widget) => widget.section === displaySection),
    ];
  }, [colorSlots, onChangeColor, widgets]);

  if (displayWidgets.every((widget) => widget.hidden)) {
    return (
      <Text c="text-secondary" px="xl" pt="xl">
        {t`This chart has no display options.`}
      </Text>
    );
  }
  return (
    <BaseChartSettings
      series={series}
      onChange={handleChange}
      chartSettings={chartSettings}
      transformedSeries={transformedSeries}
      widgets={displayWidgets}
      flex={1}
      mih={0}
    />
  );
};
