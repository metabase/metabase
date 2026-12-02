import { t } from "ttag";

import {
  Box,
  NumberInput,
  SegmentedControl,
  Switch,
  Text,
  TextInputBlurChange,
} from "metabase/ui";
import type { Widget } from "metabase/viz-core";
import type { XAxisScale, YAxisScale } from "metabase-types/api";

import {
  type Choice,
  MoreOptions,
  Option,
  SettingRow,
  SmallSelect,
} from "./DisplayControls";
import S from "./DisplayTab.module.css";
import type { CardDisplay } from "./use-card-display";

type LabelMode = "auto" | "show" | "hide";

const getLabelChoices = (): Choice<LabelMode>[] => [
  { value: "auto", label: t`Auto` },
  { value: "show", label: t`Show` },
  { value: "hide", label: t`Hide` },
];

const LABEL_MODE_SETTING = { auto: "auto", show: true, hide: false } as const;

function getLabelMode(isEnabled: boolean | "auto" | undefined): LabelMode {
  if (isEnabled === true) {
    return "show";
  }
  return isEnabled === false ? "hide" : "auto";
}

type TickLayout = "auto" | "compact" | "rotate-45" | "rotate-90";

const getTickChoices = (): Choice<TickLayout>[] => [
  { value: "auto", label: t`Auto` },
  { value: "compact", label: t`Compact` },
  { value: "rotate-45", label: t`45°` },
  { value: "rotate-90", label: t`90°` },
];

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

/** The x-axis scales the chart's data allows: the setting lists them in its widget's options. */
function getXAxisScaleChoices(
  widget: Widget | undefined,
): Choice<XAxisScale>[] {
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

const getYAxisScaleChoices = (): Choice<YAxisScale>[] => [
  { value: "linear", label: t`Linear` },
  { value: "pow", label: t`Power` },
  { value: "log", label: t`Log` },
];

export function XAxisSettings({ cardDisplay }: { cardDisplay: CardDisplay }) {
  const { settings, widgets, has, update } = cardDisplay;
  const hasLabel = has("graph.x_axis.labels_enabled");
  const hasLines = has("graph.x_axis.axis_enabled");
  const scaleChoices = getXAxisScaleChoices(widgets.get("graph.x_axis.scale"));
  if (!hasLabel && !hasLines && scaleChoices.length === 0) {
    return null;
  }

  const labelMode = getLabelMode(settings["graph.x_axis.labels_enabled"]);
  const lines = settings["graph.x_axis.axis_enabled"] ?? true;
  const tickLayout = lines === true || lines === false ? "auto" : lines;

  return (
    <Box className={S.Group}>
      <Text className={S.Heading}>{t`X-axis`}</Text>
      {hasLabel && (
        <SettingRow
          aside={
            <SmallSelect
              label={t`Show the x-axis label`}
              value={labelMode}
              choices={getLabelChoices()}
              onChange={(mode) =>
                update({
                  "graph.x_axis.labels_enabled": LABEL_MODE_SETTING[mode],
                })
              }
            />
          }
          below={
            <TextInputBlurChange
              aria-label={t`X-axis label`}
              disabled={labelMode === "hide"}
              value={settings["graph.x_axis.title_text"] ?? ""}
              onBlurChange={(event) =>
                update({ "graph.x_axis.title_text": event.target.value })
              }
            />
          }
        >
          <Text>{t`Label`}</Text>
        </SettingRow>
      )}
      {hasLines && (
        <SettingRow
          aside={
            lines !== false && (
              <MoreOptions label={t`X-axis lines and ticks options`}>
                <Option label={t`Tick labels`}>
                  <SegmentedControl
                    fullWidth
                    aria-label={t`Tick labels`}
                    value={tickLayout}
                    data={getTickChoices()}
                    onChange={(layout) =>
                      update({
                        "graph.x_axis.axis_enabled":
                          layout === "auto" ? true : layout,
                      })
                    }
                  />
                </Option>
              </MoreOptions>
            )
          }
        >
          <Switch
            label={t`Lines and ticks`}
            checked={lines !== false}
            onChange={(event) =>
              update({ "graph.x_axis.axis_enabled": event.target.checked })
            }
          />
        </SettingRow>
      )}
      {scaleChoices.length > 0 && (
        <SettingRow
          below={
            <SegmentedControl
              fullWidth
              aria-label={t`X-axis scale`}
              value={settings["graph.x_axis.scale"]}
              data={scaleChoices}
              onChange={(scale) => update({ "graph.x_axis.scale": scale })}
            />
          }
        >
          <Text>{t`Scale`}</Text>
        </SettingRow>
      )}
    </Box>
  );
}

export function YAxisSettings({ cardDisplay }: { cardDisplay: CardDisplay }) {
  const { settings, has, update } = cardDisplay;
  const hasLabel = has("graph.y_axis.labels_enabled");
  const hasLines = has("graph.y_axis.axis_enabled");
  const hasScale = has("graph.y_axis.scale");
  const hasSplit = has("graph.y_axis.auto_split");
  const hasRange = has("graph.y_axis.auto_range");
  if (!hasLabel && !hasLines && !hasScale && !hasSplit && !hasRange) {
    return null;
  }

  const labelMode = getLabelMode(settings["graph.y_axis.labels_enabled"]);
  const isAutoRange = settings["graph.y_axis.auto_range"] !== false;

  return (
    <Box className={S.Group}>
      <Text className={S.Heading}>{t`Y-axis`}</Text>
      {hasLabel && (
        <SettingRow
          aside={
            <SmallSelect
              label={t`Show the y-axis label`}
              value={labelMode}
              choices={getLabelChoices()}
              onChange={(mode) =>
                update({
                  "graph.y_axis.labels_enabled": LABEL_MODE_SETTING[mode],
                })
              }
            />
          }
          below={
            <TextInputBlurChange
              aria-label={t`Y-axis label`}
              disabled={labelMode === "hide"}
              value={settings["graph.y_axis.title_text"] ?? ""}
              onBlurChange={(event) =>
                update({ "graph.y_axis.title_text": event.target.value })
              }
            />
          }
        >
          <Text>{t`Label`}</Text>
        </SettingRow>
      )}
      {hasLines && (
        <SettingRow>
          <Switch
            label={t`Lines and ticks`}
            checked={settings["graph.y_axis.axis_enabled"] !== false}
            onChange={(event) =>
              update({ "graph.y_axis.axis_enabled": event.target.checked })
            }
          />
        </SettingRow>
      )}
      {hasScale && (
        <SettingRow
          below={
            <SegmentedControl
              fullWidth
              aria-label={t`Y-axis scale`}
              value={settings["graph.y_axis.scale"]}
              data={getYAxisScaleChoices()}
              onChange={(scale) => update({ "graph.y_axis.scale": scale })}
            />
          }
        >
          <Text>{t`Scale`}</Text>
        </SettingRow>
      )}
      {hasSplit && (
        <SettingRow>
          <Switch
            label={t`Split y-axis when necessary`}
            checked={settings["graph.y_axis.auto_split"] !== false}
            onChange={(event) =>
              update({ "graph.y_axis.auto_split": event.target.checked })
            }
          />
        </SettingRow>
      )}
      {hasRange && (
        <SettingRow
          below={
            !isAutoRange && (
              <Box className={S.Pair}>
                <NumberInput
                  label={t`Min`}
                  value={settings["graph.y_axis.min"] ?? ""}
                  onChange={(value) =>
                    typeof value === "number" &&
                    update({ "graph.y_axis.min": value })
                  }
                />
                <NumberInput
                  label={t`Max`}
                  value={settings["graph.y_axis.max"] ?? ""}
                  onChange={(value) =>
                    typeof value === "number" &&
                    update({ "graph.y_axis.max": value })
                  }
                />
              </Box>
            )
          }
        >
          <Switch
            label={t`Auto-range`}
            checked={isAutoRange}
            onChange={(event) =>
              update({ "graph.y_axis.auto_range": event.target.checked })
            }
          />
        </SettingRow>
      )}
    </Box>
  );
}
