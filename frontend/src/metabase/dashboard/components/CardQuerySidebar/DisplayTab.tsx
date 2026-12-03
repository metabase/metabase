import cx from "classnames";
import { useMemo, useState } from "react";
import { t } from "ttag";

import { useDispatch } from "metabase/redux";
import {
  Box,
  Button,
  Icon,
  NumberInput,
  SegmentedControl,
  Switch,
  Text,
  TextInputBlurChange,
  UnstyledButton,
} from "metabase/ui";
import { getSensibleVisualizations, visualizations } from "metabase/viz-core";
import {
  type CardDisplayType,
  type LegendPosition,
  type QuestionDashboardCard,
  type VisualizationDisplay,
  isCardDisplayType,
} from "metabase-types/api";

import { XAxisSettings, YAxisSettings } from "./DisplayAxes";
import {
  type Choice,
  MoreOptions,
  Option,
  SettingRow,
  SmallSelect,
} from "./DisplayControls";
import { SeriesDetail, SeriesList, getSeriesItems } from "./DisplaySeries";
import S from "./DisplayTab.module.css";
import { setCardDisplayType } from "./actions";
import { type CardDisplay, useCardDisplay } from "./use-card-display";

const SHORT_LIST_LENGTH = 3;

export const STYLE_SECTIONS = ["display", "x-axis", "y-axis"] as const;

/** The tabs of the card panel in "Style": the same settings, divided by what they are about. */
export type StyleSection = (typeof STYLE_SECTIONS)[number];

export const isStyleSection = (value: unknown): value is StyleSection =>
  STYLE_SECTIONS.some((section) => section === value);

/**
 * PROTOTYPE: the display settings of a card, one section at a time (Figma nodes 98:15917,
 * 98:16507 and 98:16972). Each control reads and writes a real chart setting, and shows only when
 * the chart, with its current data, has that setting.
 */
export function DisplayTab({
  dashcard,
  section,
}: {
  dashcard: QuestionDashboardCard;
  section: StyleSection;
}) {
  const cardDisplay = useCardDisplay(dashcard);
  const [openSeriesKey, setOpenSeriesKey] = useState<string | null>(null);
  const { display } = dashcard.card;
  const seriesItems = getSeriesItems(cardDisplay, display);
  const openSeries = seriesItems.find((item) => item.key === openSeriesKey);

  if (section === "x-axis") {
    return <XAxisSettings cardDisplay={cardDisplay} />;
  }
  if (section === "y-axis") {
    return <YAxisSettings cardDisplay={cardDisplay} />;
  }
  if (openSeries != null) {
    return (
      <SeriesDetail
        item={openSeries}
        cardDisplay={cardDisplay}
        hasShapes={display === "combo"}
        onBack={() => setOpenSeriesKey(null)}
      />
    );
  }

  return (
    <>
      {seriesItems.length > 0 && (
        <SeriesList items={seriesItems} onOpen={setOpenSeriesKey} />
      )}
      <ChartTypeSettings dashcard={dashcard} cardDisplay={cardDisplay} />
      <GeneralSettings cardDisplay={cardDisplay} />
    </>
  );
}

type SettingsProps = { cardDisplay: CardDisplay };

/**
 * The chart types to pick from, the ones that suit the data first. A pivot table is left out: it
 * needs its own kind of results, and the wells make one when they have rows, columns and values.
 */
function useChartTypes(
  cardDisplay: CardDisplay,
  current: VisualizationDisplay,
) {
  const { dataset } = cardDisplay;
  return useMemo(() => {
    const { sensibleVisualizations, nonSensibleVisualizations } =
      getSensibleVisualizations({ result: dataset });
    const all: CardDisplayType[] = [
      ...sensibleVisualizations,
      ...nonSensibleVisualizations,
    ]
      .filter(isCardDisplayType)
      .filter((display) => display !== "pivot");
    const top = all.slice(0, SHORT_LIST_LENGTH);
    const currentType = all.find((display) => display === current);
    const short =
      currentType == null || top.includes(currentType)
        ? top
        : [...top.slice(0, SHORT_LIST_LENGTH - 1), currentType];
    return { all, short };
  }, [dataset, current]);
}

function ChartTypeSettings({
  dashcard,
  cardDisplay,
}: SettingsProps & { dashcard: QuestionDashboardCard }) {
  const dispatch = useDispatch();
  const [showsAll, setShowsAll] = useState(false);
  const { settings, has, update } = cardDisplay;
  const current = dashcard.card.display;
  const chartTypes = useChartTypes(cardDisplay, current);
  const shownTypes = showsAll ? chartTypes.all : chartTypes.short;
  const stackType = settings["stackable.stack_type"] ?? null;

  return (
    <Box className={S.Group}>
      <Box className={S.Row}>
        <Box className={S.ChartTypes}>
          {shownTypes.map((display) => {
            const visualization = visualizations.get(display);
            return (
              <UnstyledButton
                key={display}
                className={cx(S.ChartType, {
                  [S.isSelected]: display === current,
                })}
                aria-pressed={display === current}
                onClick={() =>
                  dispatch(
                    setCardDisplayType({ dashcardId: dashcard.id, display }),
                  )
                }
              >
                <Icon name={visualization?.iconName ?? "unknown"} />
                <Text c="inherit">{visualization?.getUiName() ?? display}</Text>
              </UnstyledButton>
            );
          })}
        </Box>
        {chartTypes.all.length > chartTypes.short.length && (
          <Box>
            <Button
              variant="subtle"
              size="compact-sm"
              p={0}
              onClick={() => setShowsAll(!showsAll)}
            >
              {showsAll ? t`Show less` : t`Show more`}
            </Button>
          </Box>
        )}
        {has("stackable.stack_type") && (
          <>
            <Switch
              label={t`Stack series`}
              checked={stackType != null}
              onChange={(event) =>
                update({
                  "stackable.stack_type": event.target.checked
                    ? "stacked"
                    : null,
                })
              }
            />
            {stackType != null && (
              <SegmentedControl
                fullWidth
                aria-label={t`Stacking`}
                value={stackType}
                data={[
                  { value: "stacked", label: t`Stack` },
                  { value: "normalized", label: t`Stack - 100%` },
                ]}
                onChange={(value) => update({ "stackable.stack_type": value })}
              />
            )}
          </>
        )}
      </Box>
    </Box>
  );
}

type ShownLegendPosition = Exclude<LegendPosition, "off">;

const getLegendChoices = (): Choice<ShownLegendPosition>[] => [
  { value: "auto", label: t`Auto` },
  { value: "top", label: t`Top` },
  { value: "bottom", label: t`Bottom` },
  { value: "left", label: t`Left` },
  { value: "right", label: t`Right` },
];

function GeneralSettings({ cardDisplay }: SettingsProps) {
  const { settings, storedSettings, has, update } = cardDisplay;
  const legendPosition = settings["legend.position"] ?? "auto";
  const showsValues = settings["graph.show_values"] === true;
  const showsGoal = settings["graph.show_goal"] === true;
  const goalValue = settings["graph.goal_value"];
  const hasValueOptions =
    has("graph.label_value_frequency") || has("graph.label_value_formatting");

  return (
    <Box className={S.Group}>
      {has("graph.show_values") && (
        <SettingRow
          aside={
            showsValues &&
            hasValueOptions && (
              <MoreOptions label={t`Values on data points options`}>
                {has("graph.label_value_frequency") && (
                  <Option label={t`Values to show`}>
                    <SegmentedControl
                      fullWidth
                      aria-label={t`Values to show`}
                      value={settings["graph.label_value_frequency"]}
                      data={[
                        { value: "fit", label: t`Some` },
                        { value: "all", label: t`All` },
                      ]}
                      onChange={(value) =>
                        update({ "graph.label_value_frequency": value })
                      }
                    />
                  </Option>
                )}
                {has("graph.label_value_formatting") && (
                  <Option label={t`Formatting`}>
                    <SegmentedControl
                      fullWidth
                      aria-label={t`Formatting`}
                      value={settings["graph.label_value_formatting"]}
                      data={[
                        { value: "auto", label: t`Auto` },
                        { value: "compact", label: t`Compact` },
                        { value: "full", label: t`Full` },
                      ]}
                      onChange={(value) =>
                        update({ "graph.label_value_formatting": value })
                      }
                    />
                  </Option>
                )}
              </MoreOptions>
            )
          }
        >
          <Switch
            label={t`Values on data points`}
            checked={showsValues}
            onChange={(event) =>
              update({ "graph.show_values": event.target.checked })
            }
          />
        </SettingRow>
      )}
      {has("legend.position") && (
        <SettingRow
          aside={
            legendPosition !== "off" && (
              <SmallSelect
                label={t`Legend position`}
                value={legendPosition}
                choices={getLegendChoices()}
                onChange={(position) => update({ "legend.position": position })}
              />
            )
          }
        >
          <Switch
            label={t`Legend`}
            checked={legendPosition !== "off"}
            onChange={(event) =>
              update({
                "legend.position": event.target.checked ? "auto" : "off",
              })
            }
          />
        </SettingRow>
      )}
      {has("graph.show_goal") && (
        <SettingRow
          below={
            showsGoal && (
              <Box className={S.Pair}>
                <NumberInput
                  label={t`Value`}
                  // the goal can also come from a column; this field edits only a fixed number
                  value={typeof goalValue === "number" ? goalValue : ""}
                  onChange={(value) =>
                    typeof value === "number" &&
                    update({ "graph.goal_value": value })
                  }
                />
                <TextInputBlurChange
                  label={t`Label`}
                  value={settings["graph.goal_label"] ?? ""}
                  onBlurChange={(event) =>
                    update({ "graph.goal_label": event.target.value })
                  }
                />
              </Box>
            )
          }
        >
          <Switch
            label={t`Goal line`}
            checked={showsGoal}
            onChange={(event) =>
              update({ "graph.show_goal": event.target.checked })
            }
          />
        </SettingRow>
      )}
      <SettingRow>
        <Switch
          label={t`Hide this card if there are no results`}
          checked={storedSettings["card.hide_empty"] === true}
          onChange={(event) =>
            update({ "card.hide_empty": event.target.checked })
          }
        />
      </SettingRow>
    </Box>
  );
}
