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

export type DirectEditorAnchor = { x: number; y: number };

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
  title,
  chart,
  onDismiss,
  onShowAllOptions,
  onEditData,
}: {
  dashcardId: DashCardId;
  anchor: DirectEditorAnchor | undefined;
  title: string | undefined;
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
            {title && (
              <Text className={S.PreviewTitle} fw="bold" truncate>
                {title}
              </Text>
            )}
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
              <QuickOptions />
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

function QuickOptions() {
  const seriesBySource = useSeriesBySource();
  const allSeries = useMemo(
    () => Object.values(seriesBySource).flatMap((items) => items ?? []),
    [seriesBySource],
  );
  const [selectedKey, setSelectedKey] = useState<string | null>(null);
  const selectedSeries =
    allSeries.find((item) => item.key === selectedKey) ?? allSeries[0];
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
