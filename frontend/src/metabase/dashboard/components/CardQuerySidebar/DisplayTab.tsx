import cx from "classnames";
import { useMemo, useState } from "react";
import { t } from "ttag";

import { PrototypeIcon, getPrototypeIconName } from "metabase/prototype";
import { useDispatch } from "metabase/redux";
import {
  Box,
  Button,
  Icon,
  NumberInput,
  SegmentedControl,
  Switch,
  TextInputBlurChange,
  TextareaBlurChange,
  UnstyledButton,
} from "metabase/ui";
import { getSensibleVisualizations, visualizations } from "metabase/viz-core";
import {
  type CardDisplayType,
  type IconName,
  type LegendPosition,
  type QuestionDashboardCard,
  type VisualizationDisplay,
  isCardDisplayType,
} from "metabase-types/api";

import {
  type Choice,
  MoreOptions,
  Option,
  Section,
  SettingRow,
  SmallSelect,
} from "./DisplayControls";
import { type SeriesItem, SeriesList } from "./DisplaySeries";
import S from "./DisplayTab.module.css";
import { setCardDisplayType } from "./actions";
import type { CardDisplay } from "./use-card-display";

export const STYLE_TABS = ["chart", "display", "axes"] as const;

/** The tabs of the card panel in "Style". */
export type StyleTab = (typeof STYLE_TABS)[number];

export const isStyleTab = (value: unknown): value is StyleTab =>
  STYLE_TABS.some((tab) => tab === value);

type SettingsProps = { cardDisplay: CardDisplay };

/**
 * PROTOTYPE: the "Chart" tab: the chart type, then the settings of the chart as a whole (Figma
 * nodes 156:25362 and 164:14751). Each control reads and writes a real chart setting, and shows
 * only when the chart, with its current data, has that setting.
 */
export function ChartSettings({
  dashcard,
  cardDisplay,
}: SettingsProps & { dashcard: QuestionDashboardCard }) {
  return (
    <>
      <ChartTypePicker dashcard={dashcard} cardDisplay={cardDisplay} />
      <ChartOptions cardDisplay={cardDisplay} />
    </>
  );
}

/**
 * The chart types that suit the card's data, and the others. A pivot table is left out: it needs
 * its own kind of results. The type in use is always among the first ones.
 */
/** The chart types that suit the card's results, best first, and the ones that don't. */
export function useChartTypes(
  cardDisplay: CardDisplay,
  current: VisualizationDisplay,
) {
  const { dataset } = cardDisplay;
  return useMemo(() => {
    const { sensibleVisualizations, nonSensibleVisualizations } =
      getSensibleVisualizations({ result: dataset });
    const toTypes = (displays: VisualizationDisplay[]): CardDisplayType[] =>
      displays.filter(isCardDisplayType).filter((type) => type !== "pivot");
    const suited = toTypes(sensibleVisualizations);
    const others = toTypes(nonSensibleVisualizations);
    const currentType = others.find((type) => type === current);
    return {
      suited: currentType == null ? suited : [...suited, currentType],
      others: others.filter((type) => type !== current),
    };
  }, [dataset, current]);
}

function ChartTypePicker({
  dashcard,
  cardDisplay,
}: SettingsProps & { dashcard: QuestionDashboardCard }) {
  const dispatch = useDispatch();
  const [showsAll, setShowsAll] = useState(false);
  const current = dashcard.card.display;
  const { suited, others } = useChartTypes(cardDisplay, current);
  const shownTypes = showsAll ? [...suited, ...others] : suited;

  return (
    <Box className={S.ChartTypes} data-testid="chart-type-picker">
      <Box className={S.ChartTypeGrid}>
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
              <Box className={S.ChartTypeIcon}>
                <ChartTypeIcon name={visualization?.iconName ?? "unknown"} />
              </Box>
              <Box component="span" className={S.ChartTypeLabel}>
                {visualization?.getUiName() ?? display}
              </Box>
            </UnstyledButton>
          );
        })}
      </Box>
      {others.length > 0 && (
        <Button
          className={S.ShowMore}
          variant="subtle"
          size="compact-sm"
          onClick={() => setShowsAll(!showsAll)}
        >
          {showsAll ? t`Show less` : t`Show more`}
        </Button>
      )}
    </Box>
  );
}

/** A chart type's icon: the new one when there is one, else the app's. */
function ChartTypeIcon({ name }: { name: IconName }) {
  const prototypeName = getPrototypeIconName(name);
  return prototypeName != null ? (
    <PrototypeIcon name={prototypeName} />
  ) : (
    <Icon name={name} />
  );
}

type ShownLegendPosition = Exclude<LegendPosition, "off">;

const getLegendChoices = (): Choice<ShownLegendPosition>[] => [
  { value: "auto", label: t`Auto` },
  { value: "top", label: t`Top` },
  { value: "right", label: t`Right` },
  { value: "bottom", label: t`Bottom` },
  { value: "left", label: t`Left` },
];

function ChartOptions({ cardDisplay }: SettingsProps) {
  const { settings, has, update } = cardDisplay;
  const legendPosition = settings["legend.position"] ?? "auto";
  const showsValues = settings["graph.show_values"] === true;
  const showsGoal = settings["graph.show_goal"] === true;
  const goalValue = settings["graph.goal_value"];
  const hasValueOptions =
    has("graph.label_value_frequency") || has("graph.label_value_formatting");

  return (
    <>
      {has("stackable.stack_type") && (
        <SettingRow>
          <Switch
            label={t`Stack series`}
            checked={settings["stackable.stack_type"] != null}
            onChange={(event) =>
              update({
                "stackable.stack_type": event.target.checked ? "stacked" : null,
              })
            }
          />
        </SettingRow>
      )}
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
          aside={
            showsGoal && (
              <NumberInput
                className={S.SmallInput}
                aria-label={t`Goal value`}
                hideControls
                // the goal can also come from a column; this field edits only a fixed number
                value={typeof goalValue === "number" ? goalValue : ""}
                onChange={(value) =>
                  typeof value === "number" &&
                  update({ "graph.goal_value": value })
                }
              />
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
    </>
  );
}

/**
 * PROTOTYPE: the "Display" tab: the card's title and description, its series, each of which opens
 * its own page, and whether the card hides when it has no results (Figma node 162:6689).
 */
export function DisplaySettings({
  cardDisplay,
  cardName,
  seriesItems,
  onOpenSeries,
}: SettingsProps & {
  /** The card's title until it is given another one here */
  cardName: string;
  seriesItems: SeriesItem[];
  onOpenSeries: (key: string) => void;
}) {
  const { settings, storedSettings, update } = cardDisplay;
  return (
    <>
      <Section className={S.isFirst} label={t`Title and description`}>
        <Box className={S.Fields}>
          <TextInputBlurChange
            className={S.Field}
            aria-label={t`Title`}
            value={settings["card.title"] ?? cardName}
            onBlurChange={(event) =>
              update({ "card.title": event.target.value })
            }
          />
          <TextareaBlurChange
            className={S.Field}
            aria-label={t`Description`}
            placeholder={t`Add description`}
            value={settings["card.description"] ?? ""}
            onBlurChange={(event) =>
              update({ "card.description": event.target.value })
            }
          />
        </Box>
      </Section>
      {seriesItems.length > 0 && (
        <Section label={t`Series`}>
          <SeriesList items={seriesItems} onOpen={onOpenSeries} />
        </Section>
      )}
      <SettingRow>
        <Switch
          label={t`Hide the card if there are no results`}
          checked={storedSettings["card.hide_empty"] === true}
          onChange={(event) =>
            update({ "card.hide_empty": event.target.checked })
          }
        />
      </SettingRow>
    </>
  );
}
