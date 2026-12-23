import type { MouseEvent } from "react";
import { useState } from "react";

import { type CustomVisualizationProps, formatValue } from "../../../src/index";

type Settings = {
  columns?: string[];
  threshold?: number;
};

export const Visualization = (
  props: CustomVisualizationProps<Settings> & { locale: string },
) => {
  const { series, settings, renderingContext, onClick, onHover, locale } =
    props;
  const { columns, threshold } = settings;
  const { cols, rows } = series[0].data;
  const value = rows[0][0];

  const measuredTextSize = renderingContext.measureText(
    "Custom viz rendered successfully",
    { size: 14, weight: 700 },
  );
  const measuredWidth = Math.round(measuredTextSize.width);
  const measuredHeight = Math.round(measuredTextSize.height);
  const brandColor = renderingContext.getColor("core-brand");

  const [lastClickValue, setLastClickValue] = useState<number | null>(null);
  const [lastHoverValue, setLastHoverValue] = useState<number | null>(null);

  if (typeof value !== "number" || typeof threshold !== "number") {
    throw new Error("Value and threshold need to be numbers");
  }

  const handleClick = (event: MouseEvent<HTMLButtonElement>) => {
    setLastClickValue(value);
    onClick({
      value,
      column: cols[0],
      event: event.nativeEvent,
      element: event.currentTarget,
      origin: { row: rows[0], cols },
      data: [{ value, col: cols[0] }],
    });
  };

  const handleHoverEnter = (event: MouseEvent<HTMLDivElement>) => {
    setLastHoverValue(value);
    onHover({
      value,
      column: cols[0],
      event: event.nativeEvent,
      element: event.currentTarget,
      data: [{ key: cols[0].name, value, col: cols[0] }],
    });
  };

  const handleHoverLeave = () => {
    onHover(null);
  };

  return (
    <div>
      <h1>Custom viz rendered successfully</h1>
      <div>Threshold: {threshold}</div>
      <div data-testid="demo-viz-columns">
        Columns: {columns?.join(", ") ?? "none"}
      </div>
      <div>Value: {value}</div>
      <div data-testid="demo-viz-formatted-value">
        Formatted: {formatValue(value, settings.column?.(cols[0]))}
      </div>
      <div data-testid="demo-viz-locale">Locale: {locale}</div>
      <div data-testid="demo-viz-measured-width">
        Measured width: {measuredWidth}
      </div>
      <div data-testid="demo-viz-measured-height">
        Measured height: {measuredHeight}
      </div>
      <div data-testid="demo-viz-brand-color">Brand color: {brandColor}</div>
      <div data-testid="demo-viz-font-family">
        Font family: {renderingContext.fontFamily}
      </div>
      <div data-testid="demo-viz-color-scheme">
        Color scheme: {renderingContext.colorScheme}
      </div>
      <div data-testid="demo-viz-provider-props-store">
        Provider props store:{" "}
        {
          typeof (window as unknown as Record<string, unknown>)
            .METABASE_PROVIDER_PROPS_STORE
        }
      </div>
      <button
        type="button"
        data-testid="demo-viz-click-target"
        onClick={handleClick}
      >
        Click me
      </button>
      <div
        onMouseEnter={handleHoverEnter}
        onMouseLeave={handleHoverLeave}
        data-testid="demo-viz-hover-target"
      >
        Hover me
      </div>
      <div data-testid="demo-viz-last-click">
        Last clicked: {lastClickValue ?? "none"}
      </div>
      <div data-testid="demo-viz-last-hover">
        Last hovered: {lastHoverValue ?? "none"}
      </div>
    </div>
  );
};
