import type { CSSProperties, ComponentType } from "react";

import type {
  ColumnSettings,
  DashboardId,
  DatasetColumn,
  DatasetData,
  Field,
  IconName,
  RawSeries,
  Series,
  SingleSeries,
  TransformedSeries,
  VisualizationSettings,
  WidgetMount,
} from "metabase-types/api";
import type { VisualizationDisplay } from "metabase-types/api/visualization";

import type { ComputedVisualizationSettings } from "./computed-settings";
import type {
  ChartSettingColorRangeProps,
  ChartSettingGoalValueProps,
  ChartSettingMaxCategoriesProps,
  ChartSettingSegmentedControlProps,
  ChartSettingSegmentsEditorProps,
  ChartSettingSeriesOrderProps,
  ChartSettingTableColumnsProps,
  CustomVizSettingWidgetProps,
  DimensionsWidgetProps,
  SmartScalarComparisonWidgetProps,
  TreemapGroupsPickerProps,
} from "./widget-props";

export type ColumnSettingDefinition<TValue, TProps = unknown> = {
  title?: string;
  hint?: string;
  widget?: string | ComponentType<any>;
  props?: TProps;
  inline?: boolean;
  readDependencies?: string[];
  getDefault?: (col: DatasetColumn, settings: ColumnSettings) => TValue;
  getHidden?: (col: DatasetColumn, settings: ColumnSettings) => boolean;
  isValid?: (col: DatasetColumn, settings: ColumnSettings) => boolean;
  getProps?: (
    col: DatasetColumn,
    settings: ColumnSettings,
    onChange: (value: TValue) => void,
    extra: { series: Series },
  ) => TProps;
};

export type SettingsExtra = {
  dashboardId?: DashboardId;
  enableEntityNavigation?: boolean;
  forAdminSettings?: boolean;
  isDashboard?: boolean;
  series?: Series;
  settings?: VisualizationSettings;
  transformedSeries?: RawSeries | TransformedSeries;
};

/**
 * The settings viz definitions read today. Every key is optional, and an
 * `any` index signature lets any key through, so these aren't checked by key.
 */
type DefaultSettings<T> = T extends DatasetColumn
  ? ColumnSettings
  : ComputedVisualizationSettings;

/**
 * The settings `isValid` receives. They hold this setting's stored value,
 * which `isValid` is there to check, so a keyed definition sees that value as
 * `unknown`. An unkeyed definition sees it typed like every other setting:
 * every viz `isValid` reads it that way today, and would need to narrow it
 * once its visualization's definitions are keyed.
 */
type SettingsToValidate<TSettings, K extends PropertyKey> = [K] extends [never]
  ? TSettings
  : Partial<Omit<TSettings, K>> & { [P in K]?: unknown };

/**
 * A setting computed over an object `T`, such as a series or a column.
 *
 * `TSettings` and `K` key a definition: `TSettings` types the settings its
 * callbacks read, and `K` is this setting's key among them.
 * `CompleteSettingDefinitions` builds keyed definitions for a settings type.
 * Viz definitions are unkeyed, and read the loosely typed `DefaultSettings`.
 * TODO: key viz definitions one visualization at a time. Once they all are,
 * `VisualizationSettings` can lose its `any` index signature.
 *
 * `getDefault`, `getValue` and `isValid` run while the settings are being
 * computed, so they see them as `Partial`, and may only rely on the keys in
 * `readDependencies`.
 */
export type VisualizationSettingDefinition<
  T = unknown,
  TValue = unknown,
  TProps extends Record<string, unknown> = Record<string, unknown>,
  TSettings = DefaultSettings<T>,
  K extends PropertyKey = never,
> = {
  id?: string;
  title?: string;
  hint?: string;
  placeholder?: string;
  group?: string;
  index?: number;
  showColumnSetting?: boolean;
  widget?:
    | string
    | ComponentType<TProps & { id: string }>
    | WidgetMount<CustomVizSettingWidgetProps>;
  isValid?: (
    object: T,
    settings: SettingsToValidate<TSettings, K>,
    extra?: SettingsExtra,
  ) => boolean;
  getHidden?: (
    object: T,
    settings: TSettings,
    extra?: SettingsExtra,
  ) => boolean;
  getDefault?: (
    object: T,
    settings: Partial<TSettings>,
    extra?: SettingsExtra,
  ) => TValue;
  getValue?: (
    object: T,
    settings: Partial<TSettings>,
    extra?: SettingsExtra,
  ) => TValue;
  getSection?: (
    object: T,
    settings: TSettings,
    extra?: SettingsExtra,
  ) => string | undefined;
  getTitle?: (object: T, settings: TSettings, extra?: SettingsExtra) => string;
  getHint?: (object: T, settings: TSettings, extra?: SettingsExtra) => string;
  getWrapperStyle?: (
    object: T,
    settings: TSettings,
    extra?: SettingsExtra,
  ) => CSSProperties | undefined;
  autoOpenWhenUnset?: boolean;
  set?: boolean;
  persistDefault?: boolean;
  inline?: boolean;
  getProps?: (
    object: T,
    vizSettings: TSettings,
    onChange: (value: TValue) => void,
    extra: SettingsExtra | undefined,
    onChangeSettings: (value: Partial<VisualizationSettings>) => void,
  ) => Partial<TProps>;
  onChange?: (value: TValue) => void;
  onChangeSettings?: (value: Partial<VisualizationSettings>) => void;
  onUpdate?: (value: TValue, extra: SettingsExtra) => void;
  readDependencies?: Exclude<keyof TSettings & string, K>[];
  writeDependencies?: string[];
  eraseDependencies?: string[];
  // is the setting visible in the dashboard card viz settings
  dashboard?: boolean;
  useRawSeries?: boolean;
};

type KeyedSettingDefinition<
  TObject,
  TSettings,
  K extends keyof TSettings,
> = VisualizationSettingDefinition<
  TObject,
  TSettings[K],
  Record<string, unknown>,
  TSettings,
  K
>;

/**
 * The definition of the setting `K` of `TSettings`, typed by its value. It
 * checks stored values with `isValid` and has a default, so the computed
 * setting always has a valid value.
 */
export type CompleteSettingDefinition<
  TObject,
  TSettings,
  K extends keyof TSettings,
> = KeyedSettingDefinition<TObject, TSettings, K> &
  Required<
    Pick<
      KeyedSettingDefinition<TObject, TSettings, K>,
      "getDefault" | "isValid"
    >
  >;

/**
 * Definitions for every key of `TSettings`. Values can't be `undefined`, which
 * would look like a definition that threw: a setting with no value uses
 * `null`.
 */
export type CompleteSettingDefinitions<TObject, TSettings> = {
  [K in keyof TSettings & string]: undefined extends TSettings[K]
    ? never
    : CompleteSettingDefinition<TObject, TSettings, K>;
};

export type CompleteVisualizationSettingDefinition<
  T = unknown,
  TValue = unknown,
  TProps extends Record<string, unknown> = Record<string, unknown>,
> = Omit<
  VisualizationSettingDefinition<T, TValue, TProps>,
  | "getProps"
  | "getWrapperStyle"
  | "getHidden"
  | "getSection"
  | "getTitle"
  | "getHint"
> & {
  id: string;
  style?: CSSProperties;
  props: Partial<TProps>;
  hidden: boolean;
  section?: string;
  value?: TValue;
};

export type DatasetColumnSettingDefinition<
  TValue = unknown,
  TProps extends Record<string, unknown> = Record<string, unknown>,
> = VisualizationSettingDefinition<DatasetColumn, TValue, TProps>;

/**
 * current we work with DatasetColumn and Field, but their shapes are different
 */
export type FormattableColumn = Omit<DatasetColumn, "id" | "source"> & {
  id?: DatasetColumn["id"] | Field["id"];
  source?: DatasetColumn["source"];
};

export type SeriesSettingDefinition<
  TValue = unknown,
  TProps extends Record<string, unknown> = Record<string, unknown>,
> = VisualizationSettingDefinition<Series, TValue, TProps>;

export type SingleSeriesSettingDefinition<
  TValue = unknown,
  TProps extends Record<string, unknown> = Record<string, unknown>,
> = VisualizationSettingDefinition<SingleSeries, TValue, TProps>;

type Value = unknown;

type Props = Record<string, unknown>;

/** Object keys are kept in alphabetical order */
export type VisualizationSettingsDefinitions = {
  _column_title_full?: DatasetColumnSettingDefinition<Value, Props>;
  _header_unit?: DatasetColumnSettingDefinition<Value, Props>;
  _numberFormatter?: DatasetColumnSettingDefinition<Value, Props>;
  axis?: SingleSeriesSettingDefinition<Value, Props>;
  "boxplot.points_mode"?: SeriesSettingDefinition<Value, Props>;
  "boxplot.show_mean"?: SeriesSettingDefinition<Value, Props>;
  "boxplot.show_values_mode"?: SeriesSettingDefinition<Value, Props>;
  "boxplot.whisker_type"?: SeriesSettingDefinition<Value, Props>;
  "card.description"?: SeriesSettingDefinition<Value, Props>;
  "card.hide_empty"?: SeriesSettingDefinition<Value, Props>;
  "card.title"?: SeriesSettingDefinition<Value, Props>;
  click_behavior?: SeriesSettingDefinition<Value, Props>;
  color?: SingleSeriesSettingDefinition<Value, Props>;
  column?: DatasetColumnSettingDefinition<Value, Props>;
  column_settings?: DatasetColumnSettingDefinition<Value, Props>;
  column_title?: DatasetColumnSettingDefinition<Value, Props>;
  currency?: DatasetColumnSettingDefinition<Value, Props>;
  currency_in_header?: DatasetColumnSettingDefinition<Value, Props>;
  currency_position?: DatasetColumnSettingDefinition<Value, Props>;
  currency_style?: DatasetColumnSettingDefinition<Value, Props>;
  date_abbreviate?: DatasetColumnSettingDefinition<Value, Props>;
  date_separator?: DatasetColumnSettingDefinition<Value, Props>;
  date_style?: DatasetColumnSettingDefinition<Value, Props>;
  decimals?: DatasetColumnSettingDefinition<Value, Props>;
  display?: SingleSeriesSettingDefinition<Value, Props>;
  duration_precision?: DatasetColumnSettingDefinition<Value, Props>;
  duration_style?: DatasetColumnSettingDefinition<Value, Props>;
  duration_unit?: DatasetColumnSettingDefinition<Value, Props>;
  "gauge.range"?: SeriesSettingDefinition<Value, Props>;
  "gauge.segments"?: SeriesSettingDefinition<
    Value,
    ChartSettingSegmentsEditorProps
  >;
  "graph.colors"?: SeriesSettingDefinition<Value, Props>;
  "graph.dimensions"?: SeriesSettingDefinition<Value, Props>;
  "graph.goal_label"?: SeriesSettingDefinition<Value, Props>;
  "graph.goal_value"?: SeriesSettingDefinition<
    Value,
    ChartSettingGoalValueProps
  >;
  "graph.metrics"?: SeriesSettingDefinition<Value, Props>;
  /**
   * "graph.label_value_frequency" key is used for 2 different settings:
   *   - in waterfall viz and every cartesian viz - as a segmented toggle
   *   - in boxplot viz - as a switch (on/off)
   *
   * It's the only case in VisualizationSettingsDefinitions where 1 setting key has 2 meanings.
   * For simplicity, we're defaulting to segmented toggle widget in types,
   * and we make an exception for the boxplot with a cast.
   */
  "graph.label_value_frequency"?: SeriesSettingDefinition<
    Value,
    ChartSettingSegmentedControlProps
  >;
  "graph.label_value_formatting"?: SeriesSettingDefinition<Value, Props>;
  "graph.max_categories"?: SeriesSettingDefinition<
    Value,
    ChartSettingMaxCategoriesProps
  >;
  "graph.max_categories_enabled"?: SeriesSettingDefinition<Value, Props>;
  "graph.other_category_color"?: SeriesSettingDefinition<Value, Props>;
  "graph.other_category_aggregation_fn"?: SeriesSettingDefinition<Value, Props>;
  "graph.series_labels"?: SeriesSettingDefinition<Value, Props>;
  "graph.series_order"?: SeriesSettingDefinition<
    Value,
    ChartSettingSeriesOrderProps
  >;
  "graph.series_order_dimension"?: SeriesSettingDefinition<Value, Props>;
  "graph.show_goal"?: SeriesSettingDefinition<Value, Props>;
  "graph.show_mean"?: SeriesSettingDefinition<Value, Props>;
  "graph.show_stack_values"?: SeriesSettingDefinition<Value, Props>;
  "graph.show_trendline"?: SeriesSettingDefinition<Value, Props>;
  "graph.show_values"?: SeriesSettingDefinition<Value, Props>;
  "graph.split_panels"?: SeriesSettingDefinition<Value, Props>;
  "small_multiples.column"?: SeriesSettingDefinition<Value, Props>;
  "graph.stack_value_format"?: SeriesSettingDefinition<
    Value,
    ChartSettingSegmentedControlProps
  >;
  "graph.tooltip_columns"?: SeriesSettingDefinition<Value, Props>;
  "graph.tooltip_type"?: SeriesSettingDefinition<Value, Props>;
  "graph.trendline_color"?: SeriesSettingDefinition<Value, Props>;
  "graph.trendline_style"?: SeriesSettingDefinition<
    Value,
    ChartSettingSegmentedControlProps
  >;
  "graph.x_axis._is_histogram"?: SeriesSettingDefinition<Value, Props>;
  "graph.x_axis._is_numeric"?: SeriesSettingDefinition<Value, Props>;
  "graph.x_axis._is_timeseries"?: SeriesSettingDefinition<Value, Props>;
  "graph.x_axis.axis_enabled"?: SeriesSettingDefinition<Value, Props>;
  "graph.x_axis.labels_enabled"?: SeriesSettingDefinition<Value, Props>;
  "graph.x_axis.title_text"?: SeriesSettingDefinition<Value, Props>;
  "graph.x_axis.scale"?: SeriesSettingDefinition<Value, Props>;
  "graph.y_axis.auto_range"?: SeriesSettingDefinition<Value, Props>;
  "graph.y_axis.auto_split"?: SeriesSettingDefinition<Value, Props>;
  "graph.y_axis.labels_enabled"?: SeriesSettingDefinition<Value, Props>;
  "graph.y_axis.max"?: SeriesSettingDefinition<Value, Props>;
  "graph.y_axis.min"?: SeriesSettingDefinition<Value, Props>;
  "graph.y_axis.axis_enabled"?: SeriesSettingDefinition<Value, Props>;
  "graph.y_axis.right.title_text"?: SeriesSettingDefinition<Value, Props>;
  "graph.y_axis.scale"?: SeriesSettingDefinition<Value, Props>;
  "graph.y_axis.split_number"?: SeriesSettingDefinition<Value, Props>;
  "graph.y_axis.title_text"?: SeriesSettingDefinition<Value, Props>;
  "graph.y_axis.unpin_from_zero"?: SeriesSettingDefinition<Value, Props>;
  "legend.is_reversed"?: SeriesSettingDefinition<Value, Props>;
  "legend.position"?: SeriesSettingDefinition<Value, Props>;
  "line.interpolate"?: SingleSeriesSettingDefinition<Value, Props>;
  "line.marker_enabled"?: SingleSeriesSettingDefinition<Value, Props>;
  "line.missing"?: SingleSeriesSettingDefinition<Value, Props>;
  "line.size"?: SingleSeriesSettingDefinition<Value, Props>;
  "line.style"?: SingleSeriesSettingDefinition<Value, Props>;
  "link.text"?: SeriesSettingDefinition<Value, Props>;
  "link.url"?: SeriesSettingDefinition<Value, Props>;
  "map.pin_type"?: SeriesSettingDefinition<Value, Props>;
  "map.type"?: SeriesSettingDefinition<Value, Props>;
  "map.region"?: SeriesSettingDefinition<Value, Props>;
  "map.colors"?: SeriesSettingDefinition<Value, ChartSettingColorRangeProps>;
  "map.heat.radius"?: SeriesSettingDefinition<Value, Props>;
  "map.heat.blur"?: SeriesSettingDefinition<Value, Props>;
  "map.heat.min-opacity"?: SeriesSettingDefinition<Value, Props>;
  "map.heat.max-zoom"?: SeriesSettingDefinition<Value, Props>;
  markdown_template?: DatasetColumnSettingDefinition<Value, Props>;
  number_separators?: DatasetColumnSettingDefinition<Value, Props>;
  number_style?: DatasetColumnSettingDefinition<Value, Props>;
  "pie._dimensions_widget"?: SeriesSettingDefinition<
    Value,
    DimensionsWidgetProps
  >;
  "pie.decimal_places"?: SeriesSettingDefinition<Value, Props>;
  "pie.dimension"?: SeriesSettingDefinition<Value, Props>;
  "pie.metric"?: SeriesSettingDefinition<Value, Props>;
  "pie.percent_visibility"?: SeriesSettingDefinition<Value, Props>;
  "pie.rows"?: SeriesSettingDefinition<Value, Props>;
  "pie.slice_threshold"?: SeriesSettingDefinition<Value, Props>;
  "pie.show_labels"?: SeriesSettingDefinition<Value, Props>;
  "pie.show_total"?: SeriesSettingDefinition<Value, Props>;
  "pie.sort_rows"?: SeriesSettingDefinition<Value, Props>;
  "pie.sort_rows_dimension"?: SeriesSettingDefinition<Value, Props>;
  prefix?: DatasetColumnSettingDefinition<Value, Props>;
  "progress.color"?: SeriesSettingDefinition<Value, Props>;
  "progress.goal"?: SeriesSettingDefinition<Value, ChartSettingGoalValueProps>;
  "progress.value"?: SeriesSettingDefinition<Value, Props>;
  "sankey.edge_color"?: SeriesSettingDefinition<Value, Props>;
  "sankey.label_value_formatting"?: SeriesSettingDefinition<Value, Props>;
  "sankey.node_align"?: SeriesSettingDefinition<Value, Props>;
  "sankey.show_edge_color"?: SeriesSettingDefinition<Value, Props>;
  "sankey.show_edge_labels"?: SeriesSettingDefinition<Value, Props>;
  "sankey.source"?: SeriesSettingDefinition<Value, Props>;
  "sankey.target"?: SeriesSettingDefinition<Value, Props>;
  "sankey.value"?: SeriesSettingDefinition<Value, Props>;
  "scalar.compact_primary_number"?: SeriesSettingDefinition<Value, Props>;
  "scalar.comparisons"?: SeriesSettingDefinition<
    Value,
    SmartScalarComparisonWidgetProps
  >;
  "scalar.field"?: SeriesSettingDefinition<Value, Props>;
  "scalar.segments"?: SeriesSettingDefinition<
    Value,
    ChartSettingSegmentsEditorProps
  >;
  "scalar.show_comparison_value"?: SeriesSettingDefinition<Value, Props>;
  "scalar.switch_positive_negative"?: SeriesSettingDefinition<Value, Props>;
  scale?: DatasetColumnSettingDefinition<Value, Props>;
  "scatter.bubble"?: SeriesSettingDefinition<Value, Props>;
  show_series_trendline?: SingleSeriesSettingDefinition<Value, Props>;
  show_series_values?: SingleSeriesSettingDefinition<Value, Props>;
  "stackable.stack_type"?: SeriesSettingDefinition<Value, Props>;
  suffix?: DatasetColumnSettingDefinition<Value, Props>;
  "table.columns"?: SeriesSettingDefinition<
    Value,
    ChartSettingTableColumnsProps
  >;
  time_enabled?: DatasetColumnSettingDefinition<Value, Props>;
  time_style?: DatasetColumnSettingDefinition<Value, Props>;
  "timeline_events.enabled"?: SeriesSettingDefinition<Value, Props>;
  title?: SingleSeriesSettingDefinition<Value, Props>;
  "treemap._groups_widget"?: SeriesSettingDefinition<
    Value,
    TreemapGroupsPickerProps
  >;
  "treemap.grouping"?: SeriesSettingDefinition<Value, Props>;
  "treemap.rows"?: SeriesSettingDefinition<Value, Props>;
  "treemap.show_leaf_labels"?: SeriesSettingDefinition<Value, Props>;
  "treemap.show_leaf_values"?: SeriesSettingDefinition<Value, Props>;
  "treemap.show_parent_labels"?: SeriesSettingDefinition<Value, Props>;
  "treemap.show_parent_values"?: SeriesSettingDefinition<Value, Props>;
  "treemap.sub_grouping"?: SeriesSettingDefinition<Value, Props>;
  "treemap.value"?: SeriesSettingDefinition<Value, Props>;
  "trendline.color"?: SingleSeriesSettingDefinition<Value, Props>;
  "trendline.style"?: SingleSeriesSettingDefinition<
    Value,
    ChartSettingSegmentedControlProps
  >;
  view_as?: SeriesSettingDefinition<Value, Props>;
  "waterfall.decrease_color"?: SeriesSettingDefinition<Value, Props>;
  "waterfall.increase_color"?: SeriesSettingDefinition<Value, Props>;
  "waterfall.show_total"?: SeriesSettingDefinition<Value, Props>;
  "waterfall.total_color"?: SeriesSettingDefinition<Value, Props>;
  /**
   * TODO: next line should be removed when VisualizationSettingsDefinitions and VisualizationSettings are complete.
   * Once that happens, it should be possible to safely use VisualizationSettingKey for
   * both VisualizationSettings and VisualizationSettingsDefinitions.
   */
  [key: string]: any;
};

export type Widget = {
  id: string;
  section?: string;
  hidden?: boolean;
  props?: Record<string, unknown>;
  title?: string;
  widget?:
    | string
    | ComponentType<any>
    | WidgetMount<CustomVizSettingWidgetProps>;
};

export type VisualizationGridSize = {
  // grid columns
  width: number;
  // grid rows
  height: number;
};

export type VisualizationDefinition = {
  name?: string;
  noun?: string;
  getUiName: () => string;
  identifier: VisualizationDisplay;
  aliases?: string[];
  iconName?: IconName;
  iconUrl?: string;
  hasEmptyState?: boolean;
  isDev?: boolean; // is custom viz in dev mode

  maxMetricsSupported?: number;
  maxDimensionsSupported?: number;

  disableClickBehavior?: boolean;
  canSavePng?: boolean;
  noHeader?: boolean;
  noLoadingHeader?: boolean;
  hidden?: boolean;
  disableSettingsConfig?: boolean;
  supportPreviewing?: boolean;
  supportsVisualizer?: boolean;
  disableVisualizer?: boolean;

  minSize?: VisualizationGridSize;
  defaultSize?: VisualizationGridSize;

  settings?: VisualizationSettingsDefinitions;

  transformSeries?: (series: Series) => TransformedSeries;
  isSensible?: (data: DatasetData) => boolean;
  columnSettings?:
    | VisualizationSettingsDefinitions
    | ((column: FormattableColumn) => VisualizationSettingsDefinitions);
  // checkRenderable throws an error if a visualization is not renderable
  checkRenderable: (
    series: Series,
    settings: VisualizationSettings,
  ) => void | never;
  isLiveResizable?: (series: Series) => boolean;
  onDisplayUpdate?: (settings: VisualizationSettings) => VisualizationSettings;
};
