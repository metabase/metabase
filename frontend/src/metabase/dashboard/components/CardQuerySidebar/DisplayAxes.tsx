import { t } from "ttag";

import {
  Box,
  NumberInput,
  SegmentedControl,
  Switch,
  TextInputBlurChange,
} from "metabase/ui";
import type { Widget } from "metabase/viz-core";
import type { XAxisScale, YAxisScale } from "metabase-types/api";

import {
  type Choice,
  MoreOptions,
  Option,
  Section,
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

const isYAxisScale = (value: unknown): value is YAxisScale =>
  value === "linear" || value === "pow" || value === "log";

const getYAxisScaleChoices = (): Choice<YAxisScale>[] => [
  { value: "linear", label: t`Linear` },
  { value: "pow", label: t`Power` },
  { value: "log", label: t`Log` },
];

/**
 * PROTOTYPE: the "Axes" tab: the settings of the x-axis, then those of the y-axis (Figma node
 * 162:14347).
 */
export function AxesSettings({ cardDisplay }: { cardDisplay: CardDisplay }) {
  return (
    <>
      <XAxisSettings cardDisplay={cardDisplay} />
      <Box className={S.Divider} />
      <YAxisSettings cardDisplay={cardDisplay} />
    </>
  );
}

function XAxisSettings({ cardDisplay }: { cardDisplay: CardDisplay }) {
  const { settings, widgets, has, update } = cardDisplay;
  const hasLabel = has("graph.x_axis.labels_enabled");
  const hasLines = has("graph.x_axis.axis_enabled");
  const scaleChoices = getXAxisScaleChoices(widgets.get("graph.x_axis.scale"));
  const scale = scaleChoices.find(
    (choice) => choice.value === settings["graph.x_axis.scale"],
  );

  const labelMode = getLabelMode(settings["graph.x_axis.labels_enabled"]);
  const lines = settings["graph.x_axis.axis_enabled"] ?? true;
  const tickLayout = lines === true || lines === false ? "auto" : lines;

  return (
    <>
      <Section className={S.isFirst} heading={t`X-axis`}>
        <TextInputBlurChange
          className={S.Field}
          aria-label={t`X-axis label`}
          disabled={labelMode === "hide"}
          value={settings["graph.x_axis.title_text"] ?? ""}
          onBlurChange={(event) =>
            update({ "graph.x_axis.title_text": event.target.value })
          }
        />
      </Section>
      {hasLabel && (
        <SettingRow
          aside={
            <SmallSelect
              label={t`X-axis label visibility`}
              value={labelMode}
              choices={getLabelChoices()}
              onChange={(mode) =>
                update({
                  "graph.x_axis.labels_enabled": LABEL_MODE_SETTING[mode],
                })
              }
            />
          }
        >
          {t`Label visibility`}
        </SettingRow>
      )}
      {scale != null && (
        <SettingRow
          aside={
            <SmallSelect
              label={t`X-axis scale`}
              value={scale.value}
              choices={scaleChoices}
              onChange={(value) => update({ "graph.x_axis.scale": value })}
            />
          }
        >
          {t`Scale`}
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
    </>
  );
}

function YAxisSettings({ cardDisplay }: { cardDisplay: CardDisplay }) {
  const { settings, has, update } = cardDisplay;
  const labelMode = getLabelMode(settings["graph.y_axis.labels_enabled"]);
  const isAutoRange = settings["graph.y_axis.auto_range"] !== false;
  const scale = settings["graph.y_axis.scale"];

  return (
    <>
      <Section className={S.isAfterDivider} heading={t`Y-axis`}>
        <TextInputBlurChange
          className={S.Field}
          aria-label={t`Y-axis label`}
          disabled={labelMode === "hide"}
          value={settings["graph.y_axis.title_text"] ?? ""}
          onBlurChange={(event) =>
            update({ "graph.y_axis.title_text": event.target.value })
          }
        />
      </Section>
      {has("graph.y_axis.labels_enabled") && (
        <SettingRow
          aside={
            <SmallSelect
              label={t`Y-axis label visibility`}
              value={labelMode}
              choices={getLabelChoices()}
              onChange={(mode) =>
                update({
                  "graph.y_axis.labels_enabled": LABEL_MODE_SETTING[mode],
                })
              }
            />
          }
        >
          {t`Label visibility`}
        </SettingRow>
      )}
      {has("graph.y_axis.scale") && (
        <SettingRow
          aside={
            <SmallSelect
              label={t`Y-axis scale`}
              value={isYAxisScale(scale) ? scale : "linear"}
              choices={getYAxisScaleChoices()}
              onChange={(value) => update({ "graph.y_axis.scale": value })}
            />
          }
        >
          {t`Scale`}
        </SettingRow>
      )}
      {has("graph.y_axis.axis_enabled") && (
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
      {has("graph.y_axis.auto_range") && (
        <SettingRow
          below={
            !isAutoRange && (
              <>
                <NumberInput
                  className={S.Field}
                  aria-label={t`Y-axis minimum`}
                  placeholder={t`Min`}
                  hideControls
                  value={settings["graph.y_axis.min"] ?? ""}
                  onChange={(value) =>
                    typeof value === "number" &&
                    update({ "graph.y_axis.min": value })
                  }
                />
                <NumberInput
                  className={S.Field}
                  aria-label={t`Y-axis maximum`}
                  placeholder={t`Max`}
                  hideControls
                  value={settings["graph.y_axis.max"] ?? ""}
                  onChange={(value) =>
                    typeof value === "number" &&
                    update({ "graph.y_axis.max": value })
                  }
                />
              </>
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
      {has("graph.y_axis.auto_split") && (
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
    </>
  );
}
