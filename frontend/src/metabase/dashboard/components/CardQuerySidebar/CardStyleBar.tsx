import { type RefObject, useEffect, useRef, useState } from "react";
import { t } from "ttag";

import { ColorSelector } from "metabase/common/components/ColorSelector";
import { useDispatch } from "metabase/redux";
import { Box, Icon, Menu, Popover, UnstyledButton } from "metabase/ui";
import { getAccentColors } from "metabase/ui/colors/groups";
import { visualizations } from "metabase/viz-core";
import type {
  LegendPosition,
  QuestionDashboardCard,
  SeriesSettings,
  VisualizationDisplay,
} from "metabase-types/api";

import S from "./CardStyleBar.module.css";
import { getSeriesItems } from "./DisplaySeries";
import { setCardDisplayType } from "./actions";
import { useCardDisplay } from "./use-card-display";

const BAR_CHART_TYPES = ["line", "bar", "combo", "row"] as const;
type BarChartType = (typeof BAR_CHART_TYPES)[number];

/** The charts that get the bar. A row chart is only offered as a type to switch to. */
const STYLED_CHART_TYPES: readonly VisualizationDisplay[] = [
  "bar",
  "line",
  "combo",
];

export const hasStyleBar = (display: VisualizationDisplay) =>
  STYLED_CHART_TYPES.includes(display);

// long enough to move the pointer from the card to the bar, across the gap between them
const CLOSE_DELAY_MS = 250;

/**
 * Whether the pointer is over the card or its bar. The bar stays while one of its menus is open,
 * because the pointer is then over the menu, which is outside both.
 */
function useIsHovered(
  cardRef: RefObject<HTMLElement | null>,
  barRef: RefObject<HTMLElement | null>,
) {
  const [isHovered, setIsHovered] = useState(false);
  const timerRef = useRef<ReturnType<typeof setTimeout>>(undefined);

  const handleEnter = () => {
    clearTimeout(timerRef.current);
    setIsHovered(true);
  };
  const handleLeave = () => {
    clearTimeout(timerRef.current);
    timerRef.current = setTimeout(function close() {
      const hasOpenMenu =
        barRef.current?.querySelector('[aria-expanded="true"]') != null;
      if (hasOpenMenu) {
        timerRef.current = setTimeout(close, CLOSE_DELAY_MS);
      } else {
        setIsHovered(false);
      }
    }, CLOSE_DELAY_MS);
  };

  useEffect(() => {
    const card = cardRef.current;
    card?.addEventListener("mouseenter", handleEnter);
    card?.addEventListener("mouseleave", handleLeave);
    return () => {
      card?.removeEventListener("mouseenter", handleEnter);
      card?.removeEventListener("mouseleave", handleLeave);
      clearTimeout(timerRef.current);
    };
    // the handlers only touch refs and a state setter, so the first ones stay valid
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [cardRef]);

  return { isHovered, handleEnter, handleLeave };
}

/**
 * PROTOTYPE: in "Style", hovering a bar, line or combo chart shows a bar above the card with the
 * essential style choices: chart type, the color of each series, the line shape and where the
 * legend goes. Everything else stays in the side panel.
 */
export function CardStyleBar({
  dashcard,
  cardRef,
}: {
  dashcard: QuestionDashboardCard;
  cardRef: RefObject<HTMLElement | null>;
}) {
  const barRef = useRef<HTMLDivElement>(null);
  const { isHovered, handleEnter, handleLeave } = useIsHovered(cardRef, barRef);

  return (
    <Popover opened={isHovered} position="top" offset={8} withinPortal>
      <Popover.Target>
        <Box className={S.Anchor} />
      </Popover.Target>
      <Popover.Dropdown
        ref={barRef}
        className={S.Bar}
        role="toolbar"
        aria-label={t`Chart style`}
        data-testid="card-style-bar"
        onMouseEnter={handleEnter}
        onMouseLeave={handleLeave}
        // a click or a drag on the bar isn't one on the card under it
        onClick={(event) => event.stopPropagation()}
        onMouseDown={(event) => event.stopPropagation()}
      >
        <StyleControls dashcard={dashcard} />
      </Popover.Dropdown>
    </Popover>
  );
}

const getLineShapes = (): { value: string; label: string }[] => [
  { value: "linear", label: t`Straight` },
  { value: "step-after", label: t`Stepped` },
  { value: "cardinal", label: t`Curved` },
];

const getLegendPositions = (): { value: LegendPosition; label: string }[] => [
  { value: "auto", label: t`Auto` },
  { value: "top", label: t`Top` },
  { value: "right", label: t`Right` },
  { value: "bottom", label: t`Bottom` },
  { value: "left", label: t`Left` },
  { value: "off", label: t`Off` },
];

function getChartType(display: BarChartType) {
  const visualization = visualizations.get(display);
  return {
    iconName: visualization?.iconName ?? "unknown",
    label: visualization?.getUiName() ?? display,
  };
}

function StyleControls({ dashcard }: { dashcard: QuestionDashboardCard }) {
  const dispatch = useDispatch();
  const cardDisplay = useCardDisplay(dashcard);
  const { series, settings, storedSettings, update } = cardDisplay;
  const { display } = dashcard.card;
  const seriesItems = getSeriesItems(cardDisplay, display);
  const currentType = BAR_CHART_TYPES.find((type) => type === display);
  const hasLines = display === "line" || display === "combo";

  /** Changes a setting of some series, keeping the other settings they have. */
  const updateSeries = (keys: string[], change: SeriesSettings) =>
    update({
      series_settings: {
        ...storedSettings.series_settings,
        ...Object.fromEntries(
          keys.map((key) => [
            key,
            { ...storedSettings.series_settings?.[key], ...change },
          ]),
        ),
      },
    });

  const firstSeries = series?.[0];
  const lineShape =
    (firstSeries && settings.series?.(firstSeries)?.["line.interpolate"]) ??
    "linear";
  const lineShapes = getLineShapes();
  const legendPosition = settings["legend.position"] ?? "auto";
  const legendPositions = getLegendPositions();
  const legendLabel = legendPositions.find(
    (position) => position.value === legendPosition,
  )?.label;

  return (
    <>
      <Menu position="bottom-start">
        <Menu.Target>
          <UnstyledButton className={S.Control} aria-label={t`Chart type`}>
            <Icon
              name={
                currentType ? getChartType(currentType).iconName : "unknown"
              }
            />
            <Icon name="chevrondown" size={10} />
          </UnstyledButton>
        </Menu.Target>
        <Menu.Dropdown>
          {BAR_CHART_TYPES.map((type) => {
            const { iconName, label } = getChartType(type);
            return (
              <Menu.Item
                key={type}
                leftSection={<Icon name={iconName} />}
                onClick={() =>
                  dispatch(
                    setCardDisplayType({
                      dashcardId: dashcard.id,
                      display: type,
                    }),
                  )
                }
              >
                {label}
              </Menu.Item>
            );
          })}
        </Menu.Dropdown>
      </Menu>
      {seriesItems.map(
        (item) =>
          item.color != null && (
            <Box key={item.key} className={S.Color} title={item.title}>
              <ColorSelector
                value={item.color}
                colors={getAccentColors()}
                aria-label={t`Color of ${item.title}`}
                onChange={(color) => updateSeries([item.key], { color })}
              />
            </Box>
          ),
      )}
      {hasLines && (
        <Menu position="bottom-start">
          <Menu.Target>
            <UnstyledButton className={S.Control} aria-label={t`Line shape`}>
              {lineShapes.find((shape) => shape.value === lineShape)?.label ??
                t`Line shape`}
              <Icon name="chevrondown" size={10} />
            </UnstyledButton>
          </Menu.Target>
          <Menu.Dropdown>
            {lineShapes.map((shape) => (
              <Menu.Item
                key={shape.value}
                onClick={() =>
                  updateSeries(
                    seriesItems.map((item) => item.key),
                    { "line.interpolate": shape.value },
                  )
                }
              >
                {shape.label}
              </Menu.Item>
            ))}
          </Menu.Dropdown>
        </Menu>
      )}
      <Menu position="bottom-start">
        <Menu.Target>
          <UnstyledButton className={S.Control} aria-label={t`Legend position`}>
            {t`Legend ${legendLabel?.toLowerCase()}`}
            <Icon name="chevrondown" size={10} />
          </UnstyledButton>
        </Menu.Target>
        <Menu.Dropdown>
          {legendPositions.map((position) => (
            <Menu.Item
              key={position.value}
              onClick={() => update({ "legend.position": position.value })}
            >
              {position.label}
            </Menu.Item>
          ))}
        </Menu.Dropdown>
      </Menu>
    </>
  );
}
