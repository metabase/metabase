import { useCallback, useMemo } from "react";
import { t } from "ttag";

import { EntityIcon } from "metabase/common/components/EntityIcon";
import { useDispatch, useSelector } from "metabase/redux";
import {
  Box,
  Icon,
  Switch,
  TextInputBlurChange,
  TextareaBlurChange,
} from "metabase/ui";
import {
  getUsedDataSources,
  getVisualizationTitle,
  getVisualizationType,
  getVisualizerComputedSettings,
} from "metabase/visualizer/selectors";
import { isVisualizerSupportedVisualization } from "metabase/visualizer/utils";
import {
  setDisplay,
  setTitle,
  updateSettings,
} from "metabase/visualizer/visualizer.slice";
import {
  type Widget,
  isCartesianChart,
  visualizations,
} from "metabase/viz-core";
import type {
  LegendPosition,
  StackType,
  VisualizationDisplay,
  VisualizationSettings,
  XAxisScale,
  YAxisScale,
} from "metabase-types/api";

import {
  InspectorGroup,
  InspectorNumberInput,
  InspectorSection,
  InspectorSegmentedControl,
  type SegmentOption,
} from "./InspectorControls";
import S from "./InspectorControls.module.css";
import {
  SettingsSection,
  asNumber,
  asString,
  useVisualizerSettingsWidgets,
} from "./settings";

/*
 * PROTOTYPE: the Display, X-axis and Y-axis tabs of the settings panel, laid
 * out by hand after the Figma frames (nodes 38:2076, 38:3666, 38:4025).
 * Each control reads and writes a real chart setting, and shows only when the
 * chart has that setting. The settings a tab doesn't lay out by hand are
 * listed under it in the old style, so nothing is lost.
 */

const DISPLAY_TAB_SETTINGS = [
  "card.title",
  "card.description",
  "card.hide_empty",
  "stackable.stack_type",
  "graph.show_values",
  "graph.label_value_frequency",
  "graph.label_value_formatting",
  "legend.position",
  "graph.show_goal",
  "graph.goal_value",
  "graph.goal_label",
];

const X_AXIS_TAB_SETTINGS = [
  "graph.x_axis.labels_enabled",
  "graph.x_axis.title_text",
  "graph.x_axis.axis_enabled",
  "graph.x_axis.scale",
];

const Y_AXIS_TAB_SETTINGS = [
  "graph.y_axis.labels_enabled",
  "graph.y_axis.title_text",
  "graph.y_axis.right.title_text",
  "graph.y_axis.axis_enabled",
  "graph.y_axis.split_number",
  "graph.y_axis.scale",
  "graph.y_axis.auto_split",
  "graph.y_axis.auto_range",
  "graph.y_axis.unpin_from_zero",
  "graph.y_axis.min",
  "graph.y_axis.max",
];

const isVisibleWidget = (widget: Widget) =>
  widget.widget != null && !widget.hidden;

function useInspectorSettings() {
  const dispatch = useDispatch();
  const settings = useSelector(getVisualizerComputedSettings);
  const widgets = useVisualizerSettingsWidgets();

  const visibleWidgets = useMemo(
    () =>
      new Map(
        widgets.filter(isVisibleWidget).map((widget) => [widget.id, widget]),
      ),
    [widgets],
  );
  const has = useCallback(
    (id: string) => visibleWidgets.has(id),
    [visibleWidgets],
  );
  const update = useCallback(
    (change: VisualizationSettings) => {
      dispatch(updateSettings(change));
    },
    [dispatch],
  );

  return { settings, visibleWidgets, has, update };
}

/** The settings of a tab that the tab doesn't lay out by hand. */
function OtherSettings({
  tab,
  section,
  widgets,
  handled,
}: {
  tab: string;
  section: string;
  widgets: Widget[];
  handled: readonly string[];
}) {
  const otherWidgets = widgets.filter((widget) => !handled.includes(widget.id));
  if (!otherWidgets.some(isVisibleWidget)) {
    return null;
  }
  return (
    <SettingsSection
      tab={tab}
      section={section}
      widgets={otherWidgets}
      fitContent
    />
  );
}

type TabProps = {
  tab: string;
  section: string;
  widgets: Widget[];
};

const getLabelOptions = (): SegmentOption<boolean | "auto">[] => [
  { value: "auto", label: t`Auto` },
  { value: true, label: t`Show` },
  { value: false, label: t`Hide` },
];

function ChartTypeControl() {
  const dispatch = useDispatch();
  const display = useSelector(getVisualizationType);
  const dataSourceCount = useSelector(getUsedDataSources).length;

  const options = useMemo(
    () =>
      Array.from(visualizations)
        .filter(
          ([vizType, viz]) =>
            !viz.hidden &&
            viz.supportsVisualizer &&
            // A chart with several questions shares one x-axis, so it can
            // only switch between the chart types with an x-axis.
            (dataSourceCount <= 1 || isCartesianChart(vizType)),
        )
        .map(
          ([vizType, viz]): SegmentOption<VisualizationDisplay> => ({
            value: vizType,
            label: viz.getUiName(),
            icon: <EntityIcon name={viz.iconName} iconUrl={viz.iconUrl} />,
          }),
        ),
    [dataSourceCount],
  );

  // The picker offers only the chart types of the visualizer. A card with
  // another chart type keeps its type.
  if (!display || !isVisualizerSupportedVisualization(display)) {
    return null;
  }

  return (
    <InspectorGroup label={t`Chart type`}>
      <InspectorSegmentedControl
        label={t`Chart type`}
        value={display}
        options={options}
        onChange={(nextDisplay) => dispatch(setDisplay(nextDisplay))}
      />
    </InspectorGroup>
  );
}

export function DisplayTab({ tab, section, widgets }: TabProps) {
  const dispatch = useDispatch();
  const title = asString(useSelector(getVisualizationTitle));
  const { settings, has, update } = useInspectorSettings();

  const stackType = settings["stackable.stack_type"] ?? null;
  const legendPosition = settings["legend.position"] ?? "auto";
  const hasValuesSection =
    has("graph.show_values") || has("graph.label_value_formatting");

  const stackOptions: SegmentOption<StackType>[] = [
    { value: "stacked", label: t`Stack` },
    { value: "normalized", label: t`Stack - 100%` },
  ];
  const frequencyOptions: SegmentOption<"fit" | "all">[] = [
    { value: "fit", label: t`Some` },
    { value: "all", label: t`All` },
  ];
  const formattingOptions: SegmentOption<"auto" | "compact" | "full">[] = [
    { value: "auto", label: t`Auto` },
    { value: "compact", label: t`Compact` },
    { value: "full", label: t`Full` },
  ];
  const legendOptions: SegmentOption<LegendPosition>[] = [
    { value: "auto", label: t`Auto` },
    { value: "top", label: t`Top` },
    { value: "bottom", label: t`Bottom` },
    { value: "left", label: t`Left` },
    { value: "right", label: t`Right` },
  ];

  return (
    <>
      <InspectorSection withBorder={false}>
        <InspectorGroup label={t`Title and description`}>
          <Box className={S.Fields}>
            <TextInputBlurChange
              aria-label={t`Title`}
              placeholder={t`Add a title`}
              value={title ?? ""}
              onBlurChange={(event) => dispatch(setTitle(event.target.value))}
            />
            <TextareaBlurChange
              aria-label={t`Description`}
              placeholder={t`Add a description`}
              autosize
              minRows={2}
              value={settings["card.description"] ?? ""}
              onBlurChange={(event) =>
                update({ "card.description": event.target.value })
              }
            />
          </Box>
        </InspectorGroup>
      </InspectorSection>

      <InspectorSection flush>
        <ChartTypeControl />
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
              <InspectorSegmentedControl
                label={t`Stacking`}
                value={stackType}
                options={stackOptions}
                onChange={(value) => update({ "stackable.stack_type": value })}
              />
            )}
          </>
        )}
      </InspectorSection>

      {hasValuesSection && (
        <InspectorSection>
          {has("graph.show_values") && (
            <Switch
              label={t`Values on data points`}
              checked={settings["graph.show_values"] === true}
              onChange={(event) =>
                update({ "graph.show_values": event.target.checked })
              }
            />
          )}
          {has("graph.label_value_frequency") && (
            <InspectorSegmentedControl
              label={t`Values to show`}
              value={settings["graph.label_value_frequency"]}
              options={frequencyOptions}
              onChange={(value) =>
                update({ "graph.label_value_frequency": value })
              }
            />
          )}
          {has("graph.label_value_formatting") && (
            <InspectorGroup label={t`Formatting`}>
              <InspectorSegmentedControl
                label={t`Formatting`}
                value={settings["graph.label_value_formatting"]}
                options={formattingOptions}
                onChange={(value) =>
                  update({ "graph.label_value_formatting": value })
                }
              />
            </InspectorGroup>
          )}
        </InspectorSection>
      )}

      {has("legend.position") && (
        <InspectorSection>
          <Switch
            label={t`Legend`}
            checked={legendPosition !== "off"}
            onChange={(event) =>
              update({
                "legend.position": event.target.checked ? "auto" : "off",
              })
            }
          />
          {legendPosition !== "off" && (
            <InspectorGroup label={t`Position`}>
              <InspectorSegmentedControl
                label={t`Legend position`}
                value={legendPosition}
                options={legendOptions}
                onChange={(value) => update({ "legend.position": value })}
              />
            </InspectorGroup>
          )}
        </InspectorSection>
      )}

      {has("graph.show_goal") && (
        <InspectorSection>
          <Switch
            label={t`Goal line`}
            checked={settings["graph.show_goal"] === true}
            onChange={(event) =>
              update({ "graph.show_goal": event.target.checked })
            }
          />
          {has("graph.goal_value") && (
            <InspectorNumberInput
              label={t`Value`}
              // The goal can also come from a column. This input edits only
              // a fixed number.
              value={
                typeof settings["graph.goal_value"] === "number"
                  ? settings["graph.goal_value"]
                  : undefined
              }
              onChange={(value) => update({ "graph.goal_value": value ?? 0 })}
            />
          )}
          {has("graph.goal_label") && (
            <TextInputBlurChange
              label={t`Label`}
              value={settings["graph.goal_label"] ?? ""}
              onBlurChange={(event) =>
                update({ "graph.goal_label": event.target.value })
              }
            />
          )}
        </InspectorSection>
      )}

      {has("card.hide_empty") && (
        <InspectorSection>
          <Switch
            label={t`Hide this card if there are no results`}
            checked={settings["card.hide_empty"] === true}
            onChange={(event) =>
              update({ "card.hide_empty": event.target.checked })
            }
          />
        </InspectorSection>
      )}

      <OtherSettings
        tab={tab}
        section={section}
        widgets={widgets}
        handled={DISPLAY_TAB_SETTINGS}
      />
    </>
  );
}

const X_AXIS_SCALE_LABELS: Record<XAxisScale, () => string> = {
  timeseries: () => t`Timeseries`,
  ordinal: () => t`Ordinal`,
  histogram: () => t`Histogram`,
  linear: () => t`Linear`,
  pow: () => t`Power`,
  log: () => t`Log`,
};

const isXAxisScale = (value: unknown): value is XAxisScale =>
  typeof value === "string" && value in X_AXIS_SCALE_LABELS;

// The scales a chart can use depend on its data: the setting lists them in
// the `options` of its widget.
function getXAxisScaleOptions(
  widget: Widget | undefined,
): SegmentOption<XAxisScale>[] {
  const options: unknown = widget?.props?.options;
  if (!Array.isArray(options)) {
    return [];
  }
  return options
    .map((option: unknown) =>
      typeof option === "object" && option != null && "value" in option
        ? option.value
        : undefined,
    )
    .filter(isXAxisScale)
    .map((value) => ({ value, label: X_AXIS_SCALE_LABELS[value]() }));
}

export function XAxisTab({ tab, section, widgets }: TabProps) {
  const { settings, visibleWidgets, has, update } = useInspectorSettings();

  const axisEnabled = settings["graph.x_axis.axis_enabled"] ?? true;
  const scaleOptions = getXAxisScaleOptions(
    visibleWidgets.get("graph.x_axis.scale"),
  );

  // No icons yet for the three label layouts: "model" is a placeholder, as in
  // the Figma frame.
  const tickOptions: SegmentOption<
    true | "compact" | "rotate-45" | "rotate-90"
  >[] = [
    { value: true, label: t`Auto`, icon: <Icon name="sparkles" /> },
    { value: "compact", label: t`Compact`, icon: <Icon name="model" /> },
    { value: "rotate-45", label: t`45°`, icon: <Icon name="model" /> },
    { value: "rotate-90", label: t`90°`, icon: <Icon name="model" /> },
  ];

  return (
    <>
      {has("graph.x_axis.labels_enabled") && (
        <InspectorSection>
          <InspectorGroup label={t`Label`}>
            <InspectorSegmentedControl
              label={t`Show label`}
              value={settings["graph.x_axis.labels_enabled"]}
              options={getLabelOptions()}
              onChange={(value) =>
                update({ "graph.x_axis.labels_enabled": value })
              }
            />
            {has("graph.x_axis.title_text") && (
              <TextInputBlurChange
                aria-label={t`Label`}
                value={settings["graph.x_axis.title_text"] ?? ""}
                onBlurChange={(event) =>
                  update({ "graph.x_axis.title_text": event.target.value })
                }
              />
            )}
          </InspectorGroup>
        </InspectorSection>
      )}

      {has("graph.x_axis.axis_enabled") && (
        <InspectorSection>
          <Switch
            label={t`Lines and ticks`}
            checked={axisEnabled !== false}
            onChange={(event) =>
              update({ "graph.x_axis.axis_enabled": event.target.checked })
            }
          />
          {axisEnabled !== false && (
            <InspectorSegmentedControl
              label={t`Tick labels`}
              value={axisEnabled}
              options={tickOptions}
              onChange={(value) =>
                update({ "graph.x_axis.axis_enabled": value })
              }
            />
          )}
        </InspectorSection>
      )}

      {scaleOptions.length > 0 && (
        <InspectorSection>
          <InspectorGroup label={t`Scale`}>
            <InspectorSegmentedControl
              label={t`Scale`}
              value={settings["graph.x_axis.scale"]}
              options={scaleOptions}
              onChange={(value) => update({ "graph.x_axis.scale": value })}
            />
          </InspectorGroup>
        </InspectorSection>
      )}

      <OtherSettings
        tab={tab}
        section={section}
        widgets={widgets}
        handled={X_AXIS_TAB_SETTINGS}
      />
    </>
  );
}

export function YAxisTab({ tab, section, widgets }: TabProps) {
  const { settings, visibleWidgets, has, update } = useInspectorSettings();

  const hasRightAxis = has("graph.y_axis.right.title_text");
  // The chart shows this label when none is set; the setting's widget
  // computes it.
  const defaultLeftLabel = visibleWidgets.get("graph.y_axis.title_text")?.props
    ?.value;
  const leftLabel =
    settings["graph.y_axis.title_text"] ??
    (typeof defaultLeftLabel === "string" ? defaultLeftLabel : "");
  const isAutoRange = settings["graph.y_axis.auto_range"] !== false;

  const scaleOptions: SegmentOption<YAxisScale>[] = [
    { value: "linear", label: t`Linear` },
    { value: "pow", label: t`Power` },
    { value: "log", label: t`Log` },
  ];

  return (
    <>
      {has("graph.y_axis.labels_enabled") && (
        <InspectorSection>
          <InspectorGroup label={t`Label`}>
            <InspectorSegmentedControl
              label={t`Show label`}
              value={settings["graph.y_axis.labels_enabled"]}
              options={getLabelOptions()}
              onChange={(value) =>
                update({ "graph.y_axis.labels_enabled": value })
              }
            />
            {has("graph.y_axis.title_text") && (
              <TextInputBlurChange
                label={hasRightAxis ? t`Left` : undefined}
                aria-label={t`Label`}
                value={leftLabel}
                onBlurChange={(event) =>
                  update({ "graph.y_axis.title_text": event.target.value })
                }
              />
            )}
            {hasRightAxis && (
              <TextInputBlurChange
                label={t`Right`}
                value={settings["graph.y_axis.right.title_text"] ?? ""}
                onBlurChange={(event) =>
                  update({
                    "graph.y_axis.right.title_text": event.target.value,
                  })
                }
              />
            )}
          </InspectorGroup>
        </InspectorSection>
      )}

      {has("graph.y_axis.axis_enabled") && (
        <InspectorSection>
          <Switch
            label={t`Lines and ticks`}
            checked={settings["graph.y_axis.axis_enabled"] !== false}
            onChange={(event) =>
              update({ "graph.y_axis.axis_enabled": event.target.checked })
            }
          />
          {has("graph.y_axis.split_number") && (
            <InspectorNumberInput
              label={t`Number`}
              placeholder={t`Auto`}
              value={asNumber(settings["graph.y_axis.split_number"])}
              onChange={(value) =>
                update({ "graph.y_axis.split_number": value })
              }
            />
          )}
        </InspectorSection>
      )}

      {has("graph.y_axis.scale") && (
        <InspectorSection>
          <InspectorGroup label={t`Scale`}>
            <InspectorSegmentedControl
              label={t`Scale`}
              value={settings["graph.y_axis.scale"]}
              options={scaleOptions}
              onChange={(value) => update({ "graph.y_axis.scale": value })}
            />
          </InspectorGroup>
        </InspectorSection>
      )}

      {has("graph.y_axis.auto_split") && (
        <InspectorSection>
          <Switch
            label={t`Split y-axis when necessary`}
            checked={settings["graph.y_axis.auto_split"] !== false}
            onChange={(event) =>
              update({ "graph.y_axis.auto_split": event.target.checked })
            }
          />
        </InspectorSection>
      )}

      {has("graph.y_axis.auto_range") && (
        <InspectorSection>
          <Switch
            label={t`Auto-range`}
            checked={isAutoRange}
            onChange={(event) =>
              update({ "graph.y_axis.auto_range": event.target.checked })
            }
          />
          {has("graph.y_axis.unpin_from_zero") && (
            <Switch
              label={t`Unpin from zero`}
              checked={settings["graph.y_axis.unpin_from_zero"] === true}
              onChange={(event) =>
                update({ "graph.y_axis.unpin_from_zero": event.target.checked })
              }
            />
          )}
          {!isAutoRange && (
            <Box className={S.Row}>
              <InspectorNumberInput
                label={t`Min`}
                value={settings["graph.y_axis.min"]}
                onChange={(value) => update({ "graph.y_axis.min": value ?? 0 })}
              />
              <InspectorNumberInput
                label={t`Max`}
                value={settings["graph.y_axis.max"]}
                onChange={(value) =>
                  update({ "graph.y_axis.max": value ?? 100 })
                }
              />
            </Box>
          )}
        </InspectorSection>
      )}

      <OtherSettings
        tab={tab}
        section={section}
        widgets={widgets}
        handled={Y_AXIS_TAB_SETTINGS}
      />
    </>
  );
}
