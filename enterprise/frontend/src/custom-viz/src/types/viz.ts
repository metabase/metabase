import type { ComponentType } from "react";

import type { Column, RowValue, Series } from "./data";
import type { TextMeasurer } from "./measure-text";
import type {
  BaseVisualizationSettings,
  CreateDefineSetting,
  CustomVisualizationSettingDefinition,
  CustomVisualizationSettings,
} from "./viz-settings";

/**
 * Export this function to define a custom visualization.
 */
export type CreateCustomVisualization<
  TSettings extends BaseVisualizationSettings,
> = (
  props: CreateCustomVisualizationProps<TSettings>,
) => CustomVisualization<TSettings>;

export type CreateCustomVisualizationProps<
  TSettings extends BaseVisualizationSettings,
> = {
  defineSetting: ReturnType<CreateDefineSetting<TSettings>>;

  /**
   * Locale to render visualization with (e.g. "de", "ja", "en").
   */
  locale: string;
};

export type CustomVisualization<TSettings extends BaseVisualizationSettings> = {
  /**
   * Returns visualization name to be shown in the UI.
   * Defaults to the plugin name from the manifest.
   */
  getName?(): string;

  /**
   * Set to false to disable saving the question as PNG.
   */
  canSavePng?: boolean;

  /**
   * Set to true to disable the default visualization header.
   */
  noHeader?: boolean;

  /**
   * Min size on dashboard grid.
   */
  minSize?: VisualizationGridSize;

  /**
   * Default size on dashboard grid.
   */
  defaultSize?: VisualizationGridSize;

  /**
   * Visualization settings definitions.
   */
  settings?: Record<
    keyof TSettings,
    CustomVisualizationSettingDefinition<TSettings>
  >;

  /**
   * Throw here if the visualization cannot be rendered with the given data and settings.
   * Metabase shows the thrown message to the user.
   * When omitted, the visualization is always considered renderable.
   */
  checkRenderable?: (
    series: Series,
    settings: CustomVisualizationSettings<TSettings>,
  ) => void | never;

  /**
   * Mount a plugin-supplied React component into the host-provided
   * container. The host uses this to render both the visualization itself
   * and per-setting widgets; in all cases the render uses the plugin's
   * React instance (because `mount` is constructed inside the sandbox).
   */
  mount: CustomVisualizationMount;

  /**
   * Component that renders the visualization.
   */
  VisualizationComponent: ComponentType<CustomVisualizationProps<TSettings>>;

  /**
   * Static visualization renderer (server-side PNG/PDF path). Must return an `<svg>` root element;
   * any other markup is ignored and the card falls back to a table.
   */
  StaticVisualizationComponent?: ComponentType<
    CustomStaticVisualizationProps<TSettings>
  >;

  /**
   * Renders `StaticVisualizationComponent` to markup with the plugin's React (because `renderStatic`
   * is constructed inside the plugin bundle, like `mount`). Set by `defineConfig`.
   */
  renderStatic?: CustomStaticVisualizationRender<TSettings>;
};

export type VisualizationGridSize = {
  /**
   * Number of grid columns in a Metabase dashboard.
   */
  width: number;

  /**
   * Number of grid rows in a Metabase dashboard.
   */
  height: number;
};

export type ColorGetter = (colorName: string) => string;

export interface RenderingContext {
  getColor: ColorGetter;
  measureText: TextMeasurer;
  fontFamily: string;
  colorScheme: "light" | "dark";
}

export type CustomVisualizationProps<
  TSettings extends BaseVisualizationSettings,
> = {
  /**
   * Container width in pixels. `null` until the container is first measured
   */
  width: number | null;
  /**
   * Container height in pixels. `null` until the container is first measured.
   */
  height: number | null;
  series: Series;
  settings: CustomVisualizationSettings<TSettings>;
  renderingContext: RenderingContext;

  /**
   * Call with a {@link ClickObject} to open the drill-through popover for a data point.
   * Call with `null` to close an open popover, e.g. when the same element is clicked again or the chart scrolls.
   */
  onClick: (clickObject: ClickObject | null) => void;

  /**
   * Call with a {@link HoverObject} to show a tooltip for a data point.
   * Call with `null` or no argument to hide it, e.g. on mouse leave. Hiding is deferred until the next
   * tick so moving between elements doesn't flicker.
   */
  onHover: (hoverObject?: HoverObject | null) => void;
};

/**
 * Handle returned by a plugin's mount call. The host calls update() to
 * push new props (data, settings, dimensions) and unmount() on cleanup.
 */
export type CustomVisualizationMountHandle<TProps> = {
  update(props: TProps): void;
  unmount(): void;
};

/**
 * Generic mount adapter. The plugin owns its React tree and renders the
 * supplied `Component` into the host-provided container using the
 * plugin's React. Reused for the visualization and per-setting widgets.
 */
export type CustomVisualizationMount = <P extends object>(
  Component: ComponentType<P>,
  container: Element,
  initialProps: P,
) => CustomVisualizationMountHandle<P>;

export type CustomStaticVisualizationRender<
  TSettings extends Record<string, unknown>,
> = (props: CustomStaticVisualizationProps<TSettings>) => string;

export type CustomStaticVisualizationProps<
  TSettings extends Record<string, unknown>,
> = {
  series: Series;
  settings: CustomVisualizationSettings<TSettings>;
  renderingContext: RenderingContext;
  /**
   * Pixel width of the box to render into, present when the host controls the
   * layout (e.g. a dashboard grid cell in a PDF export). Undefined for
   * natural-size rendering (email, Slack).
   */
  width?: number;
  /**
   * Pixel height of the box to render into. Undefined for natural-size
   * rendering (email, Slack).
   */
  height?: number;
};

export type ClickObject = {
  /** The raw value of the clicked cell. */
  value?: RowValue;

  /** Column metadata for the clicked cell. */
  column?: Column;

  /**
   * Dimension values associated with the clicked data point.
   * For example, when clicking a bar in a bar chart, dimensions
   * contain the breakout values (e.g. the category and date) that
   * identify the clicked bar.
   */
  dimensions?: ClickObjectDimension[];

  /** The browser MouseEvent that triggered the click. Used to position popovers. */
  event?: MouseEvent;

  /** The DOM element that was clicked. Used to anchor popovers. */
  element?: Element;

  /**
   * The full row of data and column metadata for the clicked data point.
   * Provides access to the raw row values and their columns — useful when
   * the click needs context beyond the single clicked cell.
   */
  origin?: {
    /** All values in the clicked row. */
    row: RowValue[];
    /** Column metadata for each value in `row`. */
    cols: Column[];
  };

  /**
   * Column–value pairs for every column in the clicked row.
   * Used by the drill-through system to determine available actions
   * (e.g. filtering, detail views).
   */
  data?: ClickObjectDataRow[];
};

/** A single column–value pair within a {@link ClickObject.data} array. */
export interface ClickObjectDataRow {
  /** Column metadata. May be `null` for computed/custom columns. */
  col: Column | null;
  /** The raw value for this column in the clicked row. */
  value: RowValue;
}

/** A dimension value associated with a clicked data point. */
export interface ClickObjectDimension {
  /** The raw value of the dimension. */
  value: RowValue;
  /** Column metadata for the dimension. */
  column: Column;
}

/** A single data point shown as a row in the hover tooltip. */
export type HoveredDataPoint = {
  /** Label displayed in the tooltip row. */
  key: string;
  /** The raw value displayed in the tooltip row. */
  value: RowValue;
  /** Column metadata used to format the value. */
  col: Column;
};

/** A dimension value shown in the hover tooltip. */
export type HoveredDimension = {
  /** The raw dimension value. */
  value: RowValue;
  /** Column metadata for the dimension. */
  column: Column;
};

export type HoverObject = {
  /**
   * Index of the hovered series. Used by the legend to highlight
   * the active series and mute the others.
   */
  index?: number;

  /** Index of the hovered series within the series array. */
  seriesIndex?: number;

  /** The raw value of the hovered data point. Used as a single-row tooltip when `data` and `dimensions` are absent. */
  value?: unknown;

  /** Column metadata for the hovered value. Used for formatting in the tooltip. */
  column?: Column;

  /**
   * Array of column–value pairs to display as rows in the tooltip.
   * This is the primary way to provide tooltip content.
   */
  data?: HoveredDataPoint[];

  /**
   * Dimension values for the hovered data point.
   * Used as fallback tooltip content when `data` is not provided.
   */
  dimensions?: HoveredDimension[];

  /** The DOM element being hovered. Used to anchor the tooltip popover. */
  element?: Element;

  /** The browser MouseEvent. Used as a fallback anchor when `element` is not available. */
  event?: MouseEvent;
};

declare const ClickBehaviorSymbol: unique symbol;

/**
 * Opaque/engine-owned click behavior config.
 *
 * This is intentionally not a structural type: custom visualization authors
 * should treat it as an opaque value (pass through only).
 */
export type ClickBehavior = {
  readonly [ClickBehaviorSymbol]: "ClickBehavior";
};

export type BaseWidgetProps<
  TValue,
  TSettings extends BaseVisualizationSettings,
> = {
  /**
   * Form-only id for the widget's control (e.g. a label's `htmlFor`).
   * The value is arbitrary - don't interpret it.
   */
  id: string;
  value: TValue | undefined;
  onChange: (value?: TValue | null) => void;
  onChangeSettings: (settings: Partial<TSettings>) => void;
};
