import cx from "classnames";
import { useState } from "react";
import { t } from "ttag";

import { ColorSelectorPopover } from "metabase/common/components/ColorSelector/ColorSelectorPopover";
import { PrototypeIcon } from "metabase/prototype";
import {
  Box,
  Popover,
  SegmentedControl,
  TextInputBlurChange,
  UnstyledButton,
} from "metabase/ui";
import { getAccentColors } from "metabase/ui/colors/groups";
import { isCartesianChart, keyForSingleSeries } from "metabase/viz-core";
import type { SeriesSettings, VisualizationDisplay } from "metabase-types/api";

import {
  type Choice,
  Section,
  SettingRow,
  SmallSelect,
} from "./DisplayControls";
import S from "./DisplayTab.module.css";
import type { CardDisplay } from "./use-card-display";

export type SeriesItem = {
  key: string;
  title: string;
  color: string | undefined;
  display: VisualizationDisplay | undefined;
  /** The series' own settings with their values, defaults included */
  settings: SeriesSettings;
};

/** The series of a chart with axes, each with the name and color the chart shows. */
export function getSeriesItems(
  { series, settings }: CardDisplay,
  display: VisualizationDisplay,
): SeriesItem[] {
  if (series == null || !isCartesianChart(display)) {
    return [];
  }
  return series.map((single) => {
    const seriesSettings: SeriesSettings = settings.series?.(single) ?? {};
    return {
      key: keyForSingleSeries(single),
      title: seriesSettings.title ?? single.card.name ?? "",
      color: seriesSettings.color,
      display: seriesSettings.display,
      settings: seriesSettings,
    };
  });
}

/** The chart's series, in the "Display" tab. Each opens its own page (Figma node 162:7049). */
export function SeriesList({
  items,
  onOpen,
}: {
  items: SeriesItem[];
  onOpen: (key: string) => void;
}) {
  return (
    <Box className={S.SeriesList}>
      {items.map((item) => (
        <UnstyledButton
          key={item.key}
          className={S.Series}
          onClick={() => onOpen(item.key)}
        >
          <Box className={S.SeriesBody}>
            <Box
              className={S.SeriesColor}
              style={{ backgroundColor: item.color }}
            />
            <Box component="span" className={S.SeriesName}>
              {item.title}
            </Box>
          </Box>
          <PrototypeIcon
            className={S.SeriesArrow}
            name="chevronright_small"
            size={12}
          />
        </UnstyledButton>
      ))}
    </Box>
  );
}

const SHAPES = ["line", "area", "bar"] as const;

/** The charts whose series can each be drawn as a line, an area or bars. */
const CHARTS_WITH_SHAPES: readonly VisualizationDisplay[] = [
  ...SHAPES,
  "combo",
];

const INTERPOLATIONS = ["linear", "step-after", "cardinal"] as const;

const getLineSizeChoices = (): Choice<"S" | "M" | "L">[] => [
  { value: "S", label: "S" },
  { value: "M", label: "M" },
  { value: "L", label: "L" },
];

type DotsMode = "auto" | "on" | "off";

const getDotsChoices = (): Choice<DotsMode>[] => [
  { value: "auto", label: t`Auto` },
  { value: "on", label: t`On` },
  { value: "off", label: t`Off` },
];

const DOTS_SETTING: Record<DotsMode, boolean | undefined> = {
  auto: undefined,
  on: true,
  off: false,
};

type MissingMode = "zero" | "none" | "interpolate";

const getMissingChoices = (): Choice<MissingMode>[] => [
  { value: "zero", label: t`Zero` },
  { value: "none", label: t`Nothing` },
  { value: "interpolate", label: t`Linear interpolated` },
];

type AxisSide = "auto" | "left" | "right";

const getAxisChoices = (): Choice<AxisSide>[] => [
  { value: "auto", label: t`Auto` },
  { value: "left", label: t`Left` },
  { value: "right", label: t`Right` },
];

function getDotsMode(isEnabled: boolean | undefined | null): DotsMode {
  if (isEnabled == null) {
    return "auto";
  }
  return isEnabled ? "on" : "off";
}

/**
 * One series' own page: its color and name, how it is drawn and, for a line or an area, the
 * settings of the line (Figma nodes 162:13780 and 162:14144).
 */
export function SeriesDetail({
  item,
  cardDisplay,
  chartDisplay,
}: {
  item: SeriesItem;
  cardDisplay: CardDisplay;
  chartDisplay: VisualizationDisplay;
}) {
  const { settings, storedSettings, update } = cardDisplay;
  const shape = SHAPES.find((shape) => shape === item.display);
  const isLine = shape === "line" || shape === "area";
  // the same rules as the chart settings of a question: see `seriesSetting`
  const hasShapes =
    CHARTS_WITH_SHAPES.includes(chartDisplay) &&
    settings["stackable.stack_type"] == null;
  const hasAxisSide =
    chartDisplay !== "row" && settings["graph.split_panels"] !== true;
  const interpolation = INTERPOLATIONS.find(
    (value) => value === item.settings["line.interpolate"],
  );
  const lineSizeChoices = getLineSizeChoices();
  const missingChoices = getMissingChoices();
  const axisChoices = getAxisChoices();

  const updateSeries = (change: SeriesSettings) =>
    update({
      series_settings: {
        ...storedSettings.series_settings,
        [item.key]: {
          ...storedSettings.series_settings?.[item.key],
          ...change,
        },
      },
    });

  return (
    <>
      <Section className={S.isFirst}>
        <Box className={S.SeriesTitle}>
          {item.color != null && (
            <SeriesColorButton
              color={item.color}
              onChange={(color) => updateSeries({ color })}
            />
          )}
          <TextInputBlurChange
            className={S.Field}
            aria-label={t`Series name`}
            value={item.title}
            onBlurChange={(event) =>
              updateSeries({ title: event.target.value })
            }
          />
        </Box>
      </Section>
      {hasShapes && (
        <Section
          className={cx({ [S.isJoined]: isLine })}
          label={t`Display type`}
        >
          <SegmentedControl
            fullWidth
            aria-label={t`Display type`}
            value={shape}
            data={[
              {
                value: "line",
                ariaLabel: t`Line`,
                icon: <PrototypeIcon name="line" />,
              },
              {
                value: "area",
                ariaLabel: t`Area`,
                icon: <PrototypeIcon name="area" />,
              },
              {
                value: "bar",
                ariaLabel: t`Bar`,
                icon: <PrototypeIcon name="bar" />,
              },
            ]}
            onChange={(display) => updateSeries({ display })}
          />
        </Section>
      )}
      {isLine && (
        <Section
          className={cx({ [S.isContinued]: hasShapes })}
          label={t`Line shape`}
        >
          <SegmentedControl
            fullWidth
            aria-label={t`Line shape`}
            value={interpolation}
            data={[
              { value: "linear", ariaLabel: t`Straight`, icon: "straight" },
              { value: "step-after", ariaLabel: t`Stepped`, icon: "stepped" },
              { value: "cardinal", ariaLabel: t`Curved`, icon: "curved" },
            ]}
            onChange={(value) => updateSeries({ "line.interpolate": value })}
          />
        </Section>
      )}
      {isLine && (
        <>
          <SettingRow
            aside={
              <SmallSelect
                label={t`Line size`}
                value={
                  lineSizeChoices.find(
                    (choice) => choice.value === item.settings["line.size"],
                  )?.value ?? "M"
                }
                choices={lineSizeChoices}
                onChange={(size) => updateSeries({ "line.size": size })}
              />
            }
          >
            {t`Line size`}
          </SettingRow>
          <SettingRow
            aside={
              <SmallSelect
                label={t`Dots on lines`}
                value={getDotsMode(item.settings["line.marker_enabled"])}
                choices={getDotsChoices()}
                onChange={(mode) =>
                  updateSeries({ "line.marker_enabled": DOTS_SETTING[mode] })
                }
              />
            }
          >
            {t`Dots on lines`}
          </SettingRow>
          <SettingRow
            aside={
              <SmallSelect
                label={t`Replace missing values with`}
                value={
                  missingChoices.find(
                    (choice) => choice.value === item.settings["line.missing"],
                  )?.value ?? "interpolate"
                }
                choices={missingChoices}
                onChange={(missing) =>
                  updateSeries({ "line.missing": missing })
                }
              />
            }
          >
            {t`Replace missing values with`}
          </SettingRow>
        </>
      )}
      {hasAxisSide && (
        <SettingRow
          aside={
            <SmallSelect
              label={t`Y-axis position`}
              value={
                axisChoices.find(
                  (choice) => choice.value === item.settings.axis,
                )?.value ?? "auto"
              }
              choices={axisChoices}
              onChange={(side) =>
                updateSeries({ axis: side === "auto" ? undefined : side })
              }
            />
          }
        >
          {t`Y-axis position`}
        </SettingRow>
      )}
    </>
  );
}

/** The round color of a series; a click opens the colors to pick from. */
function SeriesColorButton({
  color,
  onChange,
}: {
  color: string;
  onChange: (color: string) => void;
}) {
  const [isOpen, setIsOpen] = useState(false);
  return (
    <Popover opened={isOpen} position="bottom-start" onChange={setIsOpen}>
      <Popover.Target>
        <UnstyledButton
          className={S.ColorButton}
          style={{ backgroundColor: color }}
          aria-label={t`Series color`}
          onClick={() => setIsOpen(!isOpen)}
        />
      </Popover.Target>
      <Popover.Dropdown>
        <ColorSelectorPopover
          value={color}
          colors={getAccentColors()}
          onChange={onChange}
          onClose={() => setIsOpen(false)}
        />
      </Popover.Dropdown>
    </Popover>
  );
}
