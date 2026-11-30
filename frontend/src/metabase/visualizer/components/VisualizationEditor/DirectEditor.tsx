import { type ReactNode, useMemo, useState } from "react";
import { createPortal } from "react-dom";
import { t } from "ttag";

import { ColorSelector } from "metabase/common/components/ColorSelector";
import { Box, Button, Select, Text } from "metabase/ui";
import { getNamedAccentColors } from "metabase/ui/colors/groups";
import ChartSettingsWidget from "metabase/visualizations/components/ChartSettingsWidget";
import type { DashCardId } from "metabase-types/api";

import S from "./DirectEditor.module.css";
import { useSeriesBySource } from "./SeriesManager";
import {
  SeriesSettings,
  useUpdateSeriesSettings,
  useVisualizerSettingsWidgets,
} from "./settings";

const POPOVER_WIDTH = 300;
// The popover's height is not known before it is drawn. This is only used to
// keep it on the screen when the click is near the bottom.
const POPOVER_ESTIMATED_HEIGHT = 420;
// The space kept between the popover and the mouse, and the edges of the screen.
const POPOVER_OFFSET = 12;
const SCREEN_MARGIN = 16;

// The options the popover shows, in this order. The full list is in the
// sidebar, behind "All options".
// Of one series: its chart type (line, area, bar) and, for lines, the line style.
const SERIES_OPTION_IDS = ["display", "line.style"];
// Of the whole chart: stacking, and the values on the data points.
const CHART_OPTION_IDS = ["stackable.stack_type", "graph.show_values"];

/**
 * The place of the click that opened the editor, and the series that the click
 * was on, if any: the colors of the clicked chart shape, or the name of the
 * clicked legend item.
 */
export type DirectEditorAnchor = {
  x: number;
  y: number;
  seriesColors?: string[];
  seriesName?: string;
};

// A line is thin, so a click near it counts as a click on it.
const LINE_HIT_WIDTH = "12px";

function getShapeColors(shape: SVGGeometryElement, point: DOMPoint) {
  const colors: string[] = [];
  const fill = shape.getAttribute("fill");
  const stroke = shape.getAttribute("stroke");
  if (fill != null && shape.isPointInFill(point)) {
    colors.push(fill);
  }
  if (stroke != null) {
    const strokeWidth = shape.style.strokeWidth;
    shape.style.strokeWidth = LINE_HIT_WIDTH;
    if (shape.isPointInStroke(point)) {
      colors.push(stroke);
    }
    shape.style.strokeWidth = strokeWidth;
  }
  return colors;
}

/**
 * Finds the series at a point of a dashboard card. In dashboard edit mode the
 * chart does not get mouse events, so this tests the shapes of the chart
 * itself. The charts are SVG, and a shape of a series has the series color as
 * its stroke or its fill. The legend items show the series names.
 */
export function getClickedSeries(
  card: Element,
  x: number,
  y: number,
): Pick<DirectEditorAnchor, "seriesColors" | "seriesName"> {
  const legendItem = Array.from(
    card.querySelectorAll('[data-testid="legend-item"]'),
  ).find((item) => {
    const rect = item.getBoundingClientRect();
    return (
      x >= rect.left && x <= rect.right && y >= rect.top && y <= rect.bottom
    );
  });
  if (legendItem) {
    return { seriesName: legendItem.textContent?.trim() };
  }
  // The shapes drawn last are on top, so test them first.
  const shapes = Array.from(
    card.querySelectorAll<SVGGeometryElement>("svg path, svg rect, svg circle"),
  ).reverse();
  const seriesColors = shapes.flatMap((shape) => {
    const matrix = shape.getScreenCTM()?.inverse();
    return matrix
      ? getShapeColors(shape, new DOMPoint(x, y).matrixTransform(matrix))
      : [];
  });
  return seriesColors.length > 0
    ? { seriesColors: seriesColors.map((color) => color.toLowerCase()) }
    : {};
}

function findClickedSeriesKey(
  series: { key: string; name: string; color: string | undefined }[],
  anchor: DirectEditorAnchor | undefined,
) {
  const { seriesColors = [], seriesName } = anchor ?? {};
  if (seriesName != null) {
    return series.find((item) => item.name === seriesName)?.key ?? null;
  }
  // The colors are in the order of the shapes, from the top one.
  for (const color of seriesColors) {
    const item = series.find((item) => item.color?.toLowerCase() === color);
    if (item) {
      return item.key;
    }
  }
  return null;
}

function getDashcardElement(dashcardId: DashCardId) {
  return document.querySelector<HTMLElement>(
    `[data-dashcard-id="${dashcardId}"]`,
  );
}

// Next to the click, or at the card's top left corner when the editor was not
// opened by a click on the card. Moved back when it would leave the screen.
function getPopoverPosition(
  anchor: DirectEditorAnchor | undefined,
  card: HTMLElement | null,
) {
  const rect = card?.getBoundingClientRect();
  const x = anchor?.x ?? rect?.left ?? SCREEN_MARGIN;
  const y = anchor?.y ?? rect?.top ?? SCREEN_MARGIN;
  return {
    left: Math.max(
      SCREEN_MARGIN,
      Math.min(
        x + POPOVER_OFFSET,
        window.innerWidth - POPOVER_WIDTH - SCREEN_MARGIN,
      ),
    ),
    top: Math.max(
      SCREEN_MARGIN,
      Math.min(
        y + POPOVER_OFFSET,
        window.innerHeight - POPOVER_ESTIMATED_HEIGHT - SCREEN_MARGIN,
      ),
    ),
  };
}

/**
 * PROTOTYPE: shows a few of the most used options in a small popover next to
 * the place where the card was clicked. The card shows the chart with the
 * changes. A click outside the popover keeps the changes and closes it.
 * "All options" and "Edit data" open the full editor.
 */
export function DirectEditor({
  dashcardId,
  anchor,
  chart,
  onDismiss,
  onShowAllOptions,
  onEditData,
}: {
  dashcardId: DashCardId;
  anchor: DirectEditorAnchor | undefined;
  chart: ReactNode;
  onDismiss: () => void;
  onShowAllOptions: () => void;
  onEditData: (() => void) | undefined;
}) {
  const [card] = useState(() => getDashcardElement(dashcardId));
  const [position] = useState(() => getPopoverPosition(anchor, card));

  return (
    <>
      {card &&
        createPortal(
          <Box className={S.Preview} data-testid="direct-editor-preview">
            <Box className={S.PreviewBody}>{chart}</Box>
          </Box>,
          card,
        )}
      {createPortal(
        <>
          <Box className={S.Backdrop} onMouseDown={onDismiss} />
          <Box
            className={S.Popover}
            w={POPOVER_WIDTH}
            style={position}
            role="dialog"
            aria-label={t`Chart options`}
            data-testid="direct-editor-popover"
          >
            <Box className={S.Options}>
              <QuickOptions anchor={anchor} />
            </Box>
            <Box className={S.Actions}>
              <Button flex={1} onClick={onShowAllOptions}>
                {t`All options`}
              </Button>
              {onEditData && (
                <Button flex={1} onClick={onEditData}>
                  {t`Edit data`}
                </Button>
              )}
            </Box>
          </Box>
        </>,
        document.body,
      )}
    </>
  );
}

function QuickOptions({ anchor }: { anchor: DirectEditorAnchor | undefined }) {
  const seriesBySource = useSeriesBySource();
  const allSeries = useMemo(
    () => Object.values(seriesBySource).flatMap((items) => items ?? []),
    [seriesBySource],
  );
  const [selectedKey, setSelectedKey] = useState<string | null>(null);
  // The series data loads after the popover opens, so the clicked series is
  // found on each render until the user selects a series.
  const clickedKey = findClickedSeriesKey(allSeries, anchor);
  const selectedSeries =
    allSeries.find((item) => item.key === (selectedKey ?? clickedKey)) ??
    allSeries[0];
  const updateSeriesSettings = useUpdateSeriesSettings();

  const allWidgets = useVisualizerSettingsWidgets();
  const chartWidgets = CHART_OPTION_IDS.flatMap((id) =>
    allWidgets.filter((widget) => widget.id === id && !widget.hidden),
  );

  if (!selectedSeries && chartWidgets.length === 0) {
    return (
      <Text c="text-secondary">{t`This chart has no quick options. Use "All options".`}</Text>
    );
  }

  return (
    <>
      {allSeries.length > 1 && selectedSeries && (
        <Select
          label={t`Series`}
          data={allSeries.map((item) => ({
            value: item.key,
            label: item.name,
          }))}
          value={selectedSeries.key}
          onChange={setSelectedKey}
        />
      )}
      {selectedSeries?.color && (
        <Box className={S.OptionRow}>
          {t`Color`}
          <ColorSelector
            value={selectedSeries.color}
            colors={getNamedAccentColors()}
            pillSize="small"
            onChange={(color) =>
              updateSeriesSettings(selectedSeries.key, { color })
            }
          />
        </Box>
      )}
      {selectedSeries && (
        <SeriesSettings
          // each series starts its options from its own values
          key={selectedSeries.key}
          seriesKey={selectedSeries.key}
          only={SERIES_OPTION_IDS}
        />
      )}
      {chartWidgets.map((widget) => (
        <ChartSettingsWidget
          key={widget.id}
          {...widget}
          style={{ marginLeft: 0, marginRight: 0 }}
        />
      ))}
    </>
  );
}
