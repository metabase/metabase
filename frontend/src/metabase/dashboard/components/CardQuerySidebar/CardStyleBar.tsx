import cx from "classnames";
import { type RefObject, useEffect, useRef, useState } from "react";
import { t } from "ttag";

import { ColorSelectorPopover } from "metabase/common/components/ColorSelector/ColorSelectorPopover";
import {
  PROTOTYPE_VERSION,
  PrototypeIcon,
  getPrototypeIconName,
  isVersionCOrLater,
  usePrototypeSetting,
  useUsesAppIcons,
} from "metabase/prototype";
import expandSmallIcon from "metabase/prototype_img/icons/Icon=expand-small.svg?source";
import { useDispatch } from "metabase/redux";
import { Box, Icon, Menu, Popover, UnstyledButton } from "metabase/ui";
import { getAccentColors } from "metabase/ui/colors/groups";
import { visualizations } from "metabase/viz-core";
import {
  type CardDisplayType,
  type IconName,
  type LegendPosition,
  type QuestionDashboardCard,
  type VisualizationDisplay,
  isCardDisplayType,
} from "metabase-types/api";

import S from "./CardStyleBar.module.css";
import { getSeriesItems } from "./DisplaySeries";
import { useChartTypes } from "./DisplayTab";
import { setCardDisplayType } from "./actions";
import { useCardDisplay } from "./use-card-display";

/*
 * PROTOTYPE: the bar of essential style choices above a card, in "Style".
 * Figma: "Replace the visualizer", nodes 133:10290 and 162:14716.
 */

const MAX_CHART_TYPES = 5;
const MAX_COLORS = 6;

const CHART_TYPE_CONTROL = "chart-type";
const LEGEND_CONTROL = "legend";

// The icon is a mask, not an image, so that it takes a color of the theme. The file is inlined:
// see PrototypeIcon for why it isn't emitted.
const EXPAND_ICON_MASK = `url("data:image/svg+xml;utf8,${encodeURIComponent(expandSmallIcon)}")`;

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

// the space between a card and its toolbar in "Build", from inside the card's border
const BUILD_TOOLBAR_OFFSET = 13;

/**
 * PROTOTYPE: in "Style", hovering a card shows a bar above it with the essential style choices:
 * the chart type, the colors of the series and where the legend goes. Everything else stays in
 * the side panel.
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
  const [version] = usePrototypeSetting(PROTOTYPE_VERSION);
  const isOnRight = isVersionCOrLater(version);

  return (
    <Popover
      opened={isHovered}
      // Version C: in the place of the card's toolbar in "Build", above the card's right end
      position={isOnRight ? "top-end" : "top"}
      offset={isOnRight ? BUILD_TOOLBAR_OFFSET : 8}
      withinPortal
    >
      <Popover.Target>
        <Box className={cx(S.Anchor, { [S.isOnRight]: isOnRight })} />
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

const getLegendPositions = (): { value: LegendPosition; label: string }[] => [
  { value: "auto", label: t`Auto` },
  { value: "top", label: t`Top` },
  { value: "right", label: t`Right` },
  { value: "bottom", label: t`Bottom` },
  { value: "left", label: t`Left` },
  { value: "off", label: t`Off` },
];

function getChartType(display: VisualizationDisplay) {
  const visualization = visualizations.get(display);
  return {
    iconName: visualization?.iconName ?? "unknown",
    label: visualization?.getUiName() ?? display,
  };
}

/** The most suited chart types, with the current one always among them. */
function getOfferedChartTypes(
  suited: CardDisplayType[],
  current: VisualizationDisplay,
) {
  const offered = suited.slice(0, MAX_CHART_TYPES);
  return !isCardDisplayType(current) || offered.includes(current)
    ? offered
    : [...offered.slice(0, MAX_CHART_TYPES - 1), current];
}

function StyleControls({ dashcard }: { dashcard: QuestionDashboardCard }) {
  const dispatch = useDispatch();
  const cardDisplay = useCardDisplay(dashcard);
  const { settings, storedSettings, has, update } = cardDisplay;
  const { display } = dashcard.card;
  const { suited } = useChartTypes(cardDisplay, display);
  const chartTypes = getOfferedChartTypes(suited, display);
  // One control is open at a time. The bar stops the clicks on it from reaching the document,
  // so a menu can't tell that another control was clicked and has to be closed from here.
  const [openControl, setOpenControl] = useState<string | null>(null);
  const getOpenProps = (control: string) => ({
    opened: openControl === control,
    onChange: (isOpen: boolean) => setOpenControl(isOpen ? control : null),
  });

  const coloredSeries = getSeriesItems(cardDisplay, display).flatMap((item) =>
    item.color != null ? [{ ...item, color: item.color }] : [],
  );
  const shownSeries = coloredSeries.slice(0, MAX_COLORS);
  const hiddenCount = coloredSeries.length - shownSeries.length;

  const legendPosition = settings["legend.position"] ?? "auto";
  const legendPositions = getLegendPositions();
  const legendLabel = legendPositions.find(
    (position) => position.value === legendPosition,
  )?.label;

  return (
    <>
      <Menu position="bottom-start" {...getOpenProps(CHART_TYPE_CONTROL)}>
        <Menu.Target>
          <UnstyledButton
            className={cx(S.Segment, S.isButton, S.ChartType)}
            aria-label={t`Chart type`}
          >
            <ChartTypeIcon
              name={getChartType(display).iconName}
              className={S.ChartTypeIcon}
            />
            <ExpandIcon />
          </UnstyledButton>
        </Menu.Target>
        <Menu.Dropdown>
          {chartTypes.map((type) => {
            const { iconName, label } = getChartType(type);
            return (
              <Menu.Item
                key={type}
                className={cx({ [S.MenuItemSelected]: type === display })}
                aria-current={type === display || undefined}
                leftSection={<ChartTypeIcon name={iconName} />}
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
      {shownSeries.length > 0 && (
        <Box className={cx(S.Segment, S.Colors)}>
          {shownSeries.map((item) => (
            <SeriesColor
              key={item.key}
              title={item.title}
              color={item.color}
              {...getOpenProps(item.key)}
              onColorChange={(color) =>
                update({
                  series_settings: {
                    ...storedSettings.series_settings,
                    [item.key]: {
                      ...storedSettings.series_settings?.[item.key],
                      color,
                    },
                  },
                })
              }
            />
          ))}
          {hiddenCount > 0 && (
            <Box
              component="span"
              className={S.ColorCount}
              data-testid="card-style-bar-color-count"
            >{`+${hiddenCount}`}</Box>
          )}
        </Box>
      )}
      {has("legend.position") && (
        <Menu position="bottom-end" {...getOpenProps(LEGEND_CONTROL)}>
          <Menu.Target>
            <UnstyledButton
              className={cx(S.Segment, S.isButton, S.Legend)}
              aria-label={t`Legend position`}
            >
              <Box component="span" className={S.LegendLabel}>{t`Legend`}</Box>
              <Box component="span" className={S.LegendValue}>
                {legendLabel}
              </Box>
              <ExpandIcon />
            </UnstyledButton>
          </Menu.Target>
          <Menu.Dropdown>
            {legendPositions.map((position) => (
              <Menu.Item
                key={position.value}
                className={cx({
                  [S.MenuItemSelected]: position.value === legendPosition,
                })}
                aria-current={position.value === legendPosition || undefined}
                onClick={() => update({ "legend.position": position.value })}
              >
                {position.label}
              </Menu.Item>
            ))}
          </Menu.Dropdown>
        </Menu>
      )}
    </>
  );
}

function ExpandIcon() {
  const usesAppIcons = useUsesAppIcons();
  if (usesAppIcons) {
    return (
      <Icon
        name="chevrondown"
        size={12}
        c="icon-secondary-inverse"
        aria-hidden
      />
    );
  }
  return (
    <Box
      component="span"
      className={S.ExpandIcon}
      style={{ maskImage: EXPAND_ICON_MASK }}
      aria-hidden
    />
  );
}

/** A chart type's icon: the new one when there is one, else the app's. */
function ChartTypeIcon({
  name,
  className,
}: {
  name: IconName;
  className?: string;
}) {
  const prototypeName = getPrototypeIconName(name);
  return prototypeName != null ? (
    <PrototypeIcon name={prototypeName} className={className} />
  ) : (
    <Icon name={name} className={className} />
  );
}

function SeriesColor({
  title,
  color,
  opened,
  onChange,
  onColorChange,
}: {
  title: string;
  color: string;
  opened: boolean;
  onChange: (isOpen: boolean) => void;
  onColorChange: (color: string) => void;
}) {
  return (
    <Popover opened={opened} position="bottom" onChange={onChange}>
      <Popover.Target>
        <UnstyledButton
          className={S.Color}
          style={{ backgroundColor: color }}
          title={title}
          aria-label={t`Color of ${title}`}
          aria-expanded={opened}
          onClick={() => onChange(!opened)}
        />
      </Popover.Target>
      <Popover.Dropdown>
        <ColorSelectorPopover
          value={color}
          colors={getAccentColors()}
          onChange={onColorChange}
          onClose={() => onChange(false)}
        />
      </Popover.Dropdown>
    </Popover>
  );
}
