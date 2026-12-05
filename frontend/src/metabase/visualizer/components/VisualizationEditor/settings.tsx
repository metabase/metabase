import { useCallback, useMemo } from "react";
import { t } from "ttag";
import _ from "underscore";

import { useDispatch, useSelector } from "metabase/redux";
import { Stack } from "metabase/ui";
import { BaseChartSettings } from "metabase/visualizations/components/ChartSettings";
import { useChartSettingsSections } from "metabase/visualizations/components/ChartSettings/BaseChartSettings/hooks";
import ChartSettingsWidget from "metabase/visualizations/components/ChartSettingsWidget";
import {
  getVisualizerComputedSettings,
  getVisualizerRawSeries,
  getVisualizerRawSettings,
  getVisualizerTransformedSeries,
} from "metabase/visualizer/selectors";
import { updateSettings } from "metabase/visualizer/visualizer.slice";
import {
  type ComputedVisualizationSettings,
  SERIES_SETTING_KEY,
  type VisualizationSettingsDefinitions,
  type Widget,
  getSettingsWidgets,
  getSettingsWidgetsForSeries,
} from "metabase/viz-core";
import type {
  Series,
  SingleSeries,
  VisualizationSettings,
} from "metabase-types/api";

const HIDDEN_SETTING_WIDGETS = ["card.title"];

// The settings without a declared type are `any`. These read them safely.
export const asString = (value: unknown) =>
  typeof value === "string" ? value : undefined;

export const asNumber = (value: unknown) =>
  typeof value === "number" ? value : undefined;

// The series cards show the color and the name of a series themselves.
const HIDDEN_SERIES_SETTING_WIDGETS = ["color", "title"];

export function useVisualizerSettingsWidgets() {
  const dispatch = useDispatch();
  const transformedSeries = useSelector(getVisualizerTransformedSeries);

  const handleChangeSettings = useCallback(
    (settings: VisualizationSettings) => {
      dispatch(updateSettings(settings));
    },
    [dispatch],
  );

  return useMemo(() => {
    if (transformedSeries.length === 0) {
      return [];
    }
    try {
      return getSettingsWidgetsForSeries(
        transformedSeries,
        handleChangeSettings,
        true,
      ).filter((widget) => !HIDDEN_SETTING_WIDGETS.includes(widget.id));
    } catch {
      return [];
    }
  }, [transformedSeries, handleChangeSettings]);
}

/**
 * The general settings of the chart, one tab for each settings section. The
 * settings of each series are on the series cards, not here.
 */
export function useSettingsSections(hasSeriesTab: boolean) {
  const allWidgets = useVisualizerSettingsWidgets();
  const widgets = useMemo(
    () =>
      hasSeriesTab
        ? allWidgets.filter((widget) => widget.id !== SERIES_SETTING_KEY)
        : allWidgets,
    [allWidgets, hasSeriesTab],
  );
  const { orderedSectionNames } = useChartSettingsSections({ widgets });
  // The widgets without a section go to the first section, as in
  // BaseChartSettings.
  const getSectionWidgets = useCallback(
    (section: string) =>
      widgets.filter((widget) =>
        widget.section == null
          ? section === orderedSectionNames[0]
          : String(widget.section) === section,
      ),
    [widgets, orderedSectionNames],
  );
  return { getSectionWidgets, sectionNames: orderedSectionNames };
}

export type SettingsTab = {
  value: string;
  label: string;
  /** The settings section the widgets belong to. */
  section: string;
  widgets: Widget[];
};

export const X_AXIS_TAB = "x-axis";
export const Y_AXIS_TAB = "y-axis";

const isVisibleWidget = (widget: Widget) =>
  widget.widget != null && !widget.hidden;

/**
 * PROTOTYPE: the tabs of the settings panel, one for each settings section.
 * With `hasAxisTabs`, the "Axes" section becomes two tabs, "X-axis" and
 * "Y-axis".
 */
export function useSettingsTabs(
  hasSeriesTab: boolean,
  hasAxisTabs: boolean,
): SettingsTab[] {
  const { getSectionWidgets, sectionNames } = useSettingsSections(hasSeriesTab);

  return useMemo(() => {
    const axesSection = t`Axes`;
    const displaySection = t`Display`;
    // "Display" is always the first tab. In the new design it also holds the
    // title and the chart type, so every chart has it.
    const hasDisplayTab = hasAxisTabs || sectionNames.includes(displaySection);
    const otherSectionNames = sectionNames.filter(
      (section) => section !== displaySection,
    );
    const allSectionNames = hasDisplayTab
      ? [displaySection, ...otherSectionNames]
      : otherSectionNames;
    return allSectionNames.flatMap((section): SettingsTab[] => {
      const widgets = getSectionWidgets(section);
      if (!hasAxisTabs || section !== axesSection) {
        return [{ value: section, label: section, section, widgets }];
      }
      // The settings list puts an "X-axis" or "Y-axis" heading above the
      // widgets with a `group`. The tab already says it.
      const [xAxisWidgets, yAxisWidgets] = _.partition(
        widgets.map((widget): Widget => _.omit(widget, "group")),
        (widget) => widget.id.includes(".x_axis."),
      );
      return [
        {
          value: X_AXIS_TAB,
          label: t`X-axis`,
          section,
          widgets: xAxisWidgets,
        },
        {
          value: Y_AXIS_TAB,
          label: t`Y-axis`,
          section,
          widgets: yAxisWidgets,
        },
      ].filter((tab) => tab.widgets.some(isVisibleWidget));
    });
  }, [getSectionWidgets, sectionNames, hasAxisTabs]);
}

export function SettingsSection({
  tab,
  widgets,
  section,
  fitContent = false,
}: {
  /** Two tabs can show the same section; a different `tab` resets the list. */
  tab?: string;
  widgets: Widget[];
  section: string;
  /** PROTOTYPE: as tall as its settings, for a list inside a scrolling tab. */
  fitContent?: boolean;
}) {
  const dispatch = useDispatch();
  const series = useSelector(getVisualizerRawSeries);
  const transformedSeries = useSelector(getVisualizerTransformedSeries);
  const settings = useSelector(getVisualizerComputedSettings);

  const handleChangeSettings = useCallback(
    (settings: VisualizationSettings) => {
      dispatch(updateSettings(settings));
    },
    [dispatch],
  );

  return (
    <BaseChartSettings
      // BaseChartSettings keeps the selected section in its state.
      key={tab ?? section}
      initial={{ section }}
      series={series}
      transformedSeries={transformedSeries}
      chartSettings={settings}
      widgets={widgets}
      onChange={handleChangeSettings}
      h={fitContent ? "auto" : undefined}
    />
  );
}

// The props that `nestedSettings` in viz-core gives to the widget of
// `series_settings`.
type SeriesSettingsWidgetProps = {
  series: Series;
  objects: SingleSeries[];
  extra: Record<string, unknown>;
  getObjectKey: (object: SingleSeries) => string;
  getSettingDefinitionsForObject: (
    series: Series,
    object: SingleSeries,
  ) => VisualizationSettingsDefinitions;
  getComputedSettingsForObject: (
    series: Series,
    object: SingleSeries,
    storedSettings: VisualizationSettings,
    extra: Record<string, unknown>,
  ) => ComputedVisualizationSettings;
};

export function useUpdateSeriesSettings() {
  const dispatch = useDispatch();
  const rawSettings = useSelector(getVisualizerRawSettings);
  return useCallback(
    (key: string, change: VisualizationSettings) => {
      const seriesSettings = rawSettings[SERIES_SETTING_KEY] ?? {};
      dispatch(
        updateSettings({
          [SERIES_SETTING_KEY]: {
            ...seriesSettings,
            [key]: { ...seriesSettings[key], ...change },
          },
        }),
      );
    },
    [dispatch, rawSettings],
  );
}

/** The settings of one series of the chart, as in the "Display" tab. */
export function SeriesSettings({
  seriesKey,
  only,
}: {
  seriesKey: string;
  /** PROTOTYPE: show only the settings with these ids. All of them by default. */
  only?: readonly string[];
}) {
  const allWidgets = useVisualizerSettingsWidgets();
  const rawSettings = useSelector(getVisualizerRawSettings);
  const updateSeriesSettings = useUpdateSeriesSettings();

  const widgets = useMemo(() => {
    const seriesWidget = allWidgets.find(
      (widget) => widget.id === SERIES_SETTING_KEY,
    );
    if (!seriesWidget?.props) {
      return [];
    }
    // See the type: these props come from `nestedSettings`.
    const props = seriesWidget.props as SeriesSettingsWidgetProps;
    const object = props.objects.find(
      (object) => props.getObjectKey(object) === seriesKey,
    );
    if (!object) {
      return [];
    }
    const storedSettings = rawSettings[SERIES_SETTING_KEY]?.[seriesKey] ?? {};
    const definitions = props.getSettingDefinitionsForObject(
      props.series,
      object,
    );
    return getSettingsWidgets(
      definitions,
      storedSettings,
      props.getComputedSettingsForObject(
        props.series,
        object,
        storedSettings,
        props.extra,
      ),
      object,
      (change) => updateSeriesSettings(seriesKey, change),
      props.extra,
    ).filter(
      (widget) =>
        !widget.hidden &&
        !HIDDEN_SERIES_SETTING_WIDGETS.includes(widget.id) &&
        (only == null || only.includes(widget.id)),
    );
  }, [allWidgets, rawSettings, seriesKey, updateSeriesSettings, only]);

  return (
    <Stack gap={0}>
      {widgets.map((widget) => (
        <ChartSettingsWidget
          key={widget.id}
          {...widget}
          style={{ marginLeft: 0, marginRight: 0 }}
        />
      ))}
    </Stack>
  );
}
