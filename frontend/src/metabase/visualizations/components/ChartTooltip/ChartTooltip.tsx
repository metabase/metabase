import { useLayoutEffect, useRef, useState } from "react";
import _ from "underscore";

import { PLUGIN_CONTENT_TRANSLATION } from "metabase/content-translation/plugins";
import { Box, Portal, Tooltip } from "metabase/ui";
import { getEventTarget } from "metabase/utils/dom";
import type { HoveredObject } from "metabase/viz-core";
import type { VisualizationSettings } from "metabase-types/api";

import KeyValuePairChartTooltip from "./KeyValuePairChartTooltip";

export interface ChartTooltipProps {
  hovered?: HoveredObject | null;
  settings: VisualizationSettings;
}

type TargetRect = Pick<DOMRect, "left" | "top" | "width" | "height">;

function hasSamePosition(first: TargetRect, second: TargetRect) {
  return (
    first.left === second.left &&
    first.top === second.top &&
    first.width === second.width &&
    first.height === second.height
  );
}

interface TooltipDisplay {
  hovered: HoveredObject;
  settings: VisualizationSettings;
  rect: TargetRect;
  opened: boolean;
}

export const ChartTooltipContent = ({
  hovered,
  settings,
}: ChartTooltipProps) => {
  if (!hovered) {
    return null;
  }

  return <KeyValuePairChartTooltip hovered={hovered} settings={settings} />;
};

const ChartTooltip = ({
  hovered: untranslatedHoveredObject,
  settings,
}: ChartTooltipProps) => {
  const hovered =
    PLUGIN_CONTENT_TRANSLATION.useTranslateFieldValuesInHoveredObject(
      untranslatedHoveredObject,
    );

  const lastElementRect = useRef<TargetRect | null>(null);
  const [display, setDisplay] = useState<TooltipDisplay | null>(null);

  // Chart geometry can change on a commit without changing the hover object.
  useLayoutEffect(syncTooltip);

  function syncTooltip() {
    const elementRect = hovered?.element?.getBoundingClientRect();
    // ECharts can temporarily detach the anchor. Keep its committed position.
    if (elementRect && (elementRect.width !== 0 || elementRect.height !== 0)) {
      lastElementRect.current = elementRect;
    }

    if (
      hovered &&
      (hovered.value !== undefined ||
        !_.isEmpty(hovered.data) ||
        !_.isEmpty(hovered.dimensions))
    ) {
      const rect =
        (elementRect && lastElementRect.current) ??
        (hovered.event &&
          getEventTarget(hovered.event).getBoundingClientRect());
      if (rect) {
        if (
          !display?.opened ||
          display.hovered !== hovered ||
          display.settings !== settings ||
          !hasSamePosition(display.rect, rect)
        ) {
          setDisplay({ hovered, settings, rect, opened: true });
        }
        return;
      }
    }

    // Keep the committed label and position while the tooltip fades out.
    if (display?.opened) {
      setDisplay({ ...display, opened: false });
    }
  }

  return (
    <Portal>
      <Tooltip
        opened={display?.opened ?? false}
        label={
          display && (
            <ChartTooltipContent
              hovered={display.hovered}
              settings={display.settings}
            />
          )
        }
        styles={{ tooltip: { maxWidth: "unset" } }}
      >
        <Box
          data-testid="chart-tooltip-proxy"
          style={{
            position: "fixed",
            left: display?.rect.left ?? 0,
            top: display?.rect.top ?? 0,
            width: display?.rect.width ?? 0,
            height: display?.rect.height ?? 0,
            pointerEvents: "none",
          }}
        />
      </Tooltip>
    </Portal>
  );
};

// eslint-disable-next-line import/no-default-export -- deprecated usage
export default ChartTooltip;
