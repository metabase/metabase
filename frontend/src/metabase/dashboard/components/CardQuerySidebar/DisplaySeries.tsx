import { t } from "ttag";

import { ColorSelector } from "metabase/common/components/ColorSelector";
import {
  Box,
  Icon,
  SegmentedControl,
  Text,
  TextInputBlurChange,
  UnstyledButton,
} from "metabase/ui";
import { getAccentColors } from "metabase/ui/colors/groups";
import { isCartesianChart, keyForSingleSeries } from "metabase/viz-core";
import type { SeriesSettings, VisualizationDisplay } from "metabase-types/api";

import { type Choice, SettingRow } from "./DisplayControls";
import S from "./DisplayTab.module.css";
import type { CardDisplay } from "./use-card-display";

export type SeriesItem = {
  key: string;
  title: string;
  color: string | undefined;
  display: VisualizationDisplay | undefined;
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
    const seriesSettings = settings.series?.(single);
    return {
      key: keyForSingleSeries(single),
      title: seriesSettings?.title ?? single.card.name ?? "",
      color: seriesSettings?.color,
      display: seriesSettings?.display,
    };
  });
}

/** The list of series at the top of the Display tab. */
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
          <Box
            className={S.SeriesColor}
            style={{ backgroundColor: item.color }}
          />
          <Text className={S.SeriesName} fw="bold">
            {item.title}
          </Text>
          <Icon className={S.SeriesArrow} name="chevronright" size={12} />
        </UnstyledButton>
      ))}
    </Box>
  );
}

type SeriesShape = "line" | "area" | "bar";

const getShapeChoices = (): Choice<SeriesShape>[] => [
  { value: "line", label: t`Line` },
  { value: "area", label: t`Area` },
  { value: "bar", label: t`Bar` },
];

/** One series' own page: its name, its color and, on a combo chart, its shape. */
export function SeriesDetail({
  item,
  cardDisplay,
  hasShapes,
  onBack,
}: {
  item: SeriesItem;
  cardDisplay: CardDisplay;
  hasShapes: boolean;
  onBack: () => void;
}) {
  const { storedSettings, update } = cardDisplay;
  const shapeChoices = getShapeChoices();
  const shape = shapeChoices.find((choice) => choice.value === item.display);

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
      <Box className={S.SeriesList}>
        <UnstyledButton className={S.Series} onClick={onBack}>
          <Icon className={S.SeriesArrow} name="chevronleft" size={12} />
          <Text className={S.SeriesName} fw="bold">
            {item.title}
          </Text>
        </UnstyledButton>
      </Box>
      <Box className={S.Group}>
        <SettingRow
          below={
            <TextInputBlurChange
              aria-label={t`Name`}
              value={item.title}
              onBlurChange={(event) =>
                updateSeries({ title: event.target.value })
              }
            />
          }
        >
          <Text>{t`Name`}</Text>
        </SettingRow>
        {item.color != null && (
          <SettingRow
            aside={
              <ColorSelector
                value={item.color}
                colors={getAccentColors()}
                onChange={(color) => updateSeries({ color })}
              />
            }
          >
            <Text>{t`Color`}</Text>
          </SettingRow>
        )}
        {hasShapes && (
          <SettingRow
            below={
              <SegmentedControl
                fullWidth
                aria-label={t`Shape`}
                value={shape?.value}
                data={shapeChoices}
                onChange={(display) => updateSeries({ display })}
              />
            }
          >
            <Text>{t`Shape`}</Text>
          </SettingRow>
        )}
      </Box>
    </>
  );
}
