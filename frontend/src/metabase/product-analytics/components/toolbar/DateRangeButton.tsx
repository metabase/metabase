import { useLayoutEffect, useState } from "react";
import { t } from "ttag";

import { DatePicker } from "metabase/querying/common/components/DatePicker";
import type { DatePickerOperator } from "metabase/querying/common/types";
import { getDateFilterDisplayName } from "metabase/querying/filters/utils/dates";
import { serializeDateParameterValue } from "metabase/querying/parameters/utils/parsing";
import { Box, Button, Divider, Group, Icon, Popover, Stack } from "metabase/ui";
import ChartSettingsWidget from "metabase/visualizations/components/ChartSettingsWidget";

import type { AnalysisSettingWidget } from "../../analyses/config";
import type { CommonSettings } from "../../analyses/types";
import { parseDateRange } from "../../date-range";

/**
 * The operators dashboard date filters offer. "Is empty" and "Not empty" have
 * no date filter string.
 */
const DATE_RANGE_OPERATORS: DatePickerOperator[] = [
  "=",
  ">",
  "<",
  "between",
  "!=",
];

// ChartSettingsWidget insets itself for the chart settings sidebar.
const WIDGET_STYLE = { marginInline: 0 };

type SettingChanges = Partial<CommonSettings>;

/**
 * The settings the popover shows with the date range, for the analysis's
 * settings with `changes` on top.
 */
export type DateRangeWidgetsGetter = (
  changes: SettingChanges,
  onChange: (changes: SettingChanges) => void,
) => AnalysisSettingWidget[];

type DateRangeFormProps = {
  value: string;
  getWidgets: DateRangeWidgetsGetter | undefined;
  onSubmit: (changes: SettingChanges) => void;
};

type SubmitSlotMarkerProps = {
  onChangeCount: (getCount: (count: number) => number) => void;
};

// The picker draws a submit button only in some of its views, and doesn't say
// which one it shows. This is drawn with the button, so the form can count.
const SubmitSlotMarker = ({ onChangeCount }: SubmitSlotMarkerProps) => {
  useLayoutEffect(() => {
    onChangeCount((count) => count + 1);
    return () => onChangeCount((count) => count - 1);
  }, [onChangeCount]);
  return null;
};

type WidgetListProps = {
  widgets: AnalysisSettingWidget[];
};

const WidgetList = ({ widgets }: WidgetListProps) => (
  <>
    {widgets.map((widget) => (
      <ChartSettingsWidget key={widget.id} {...widget} style={WIDGET_STYLE} />
    ))}
  </>
);

const DateRangeForm = ({ value, getWidgets, onSubmit }: DateRangeFormProps) => {
  const [widgetChanges, setWidgetChanges] = useState<SettingChanges>({});
  const [submitSlotCount, setSubmitSlotCount] = useState(0);

  const getShownWidgets = (dateRange: string) =>
    (
      getWidgets?.({ ...widgetChanges, date_range: dateRange }, (changes) =>
        setWidgetChanges((previous) => ({ ...previous, ...changes })),
      ) ?? []
    ).filter((widget) => !widget.hidden);

  // A view with no submit button applies a range as it is picked, so there
  // the widgets go by the applied range and get a button of their own.
  const ownWidgets = submitSlotCount === 0 ? getShownWidgets(value) : [];

  return (
    <>
      <DatePicker
        value={parseDateRange(value)}
        availableOperators={DATE_RANGE_OPERATORS}
        renderSubmitButton={({ value: pickedDateRange, isDisabled }) => {
          const submitButton = (
            <>
              <SubmitSlotMarker onChangeCount={setSubmitSlotCount} />
              <Button type="submit" variant="filled" disabled={isDisabled}>
                {t`Apply`}
              </Button>
            </>
          );
          const widgets = getShownWidgets(
            serializeDateParameterValue(pickedDateRange),
          );
          if (widgets.length === 0) {
            return submitButton;
          }
          return (
            <Stack w={0} miw="100%" gap={0}>
              <Box pl={pickedDateRange.type === "relative" ? 0 : "sm"}>
                <WidgetList widgets={widgets} />
              </Box>
              <Group justify="flex-end">{submitButton}</Group>
            </Stack>
          );
        }}
        onChange={(newDateRange) => {
          const newValue = serializeDateParameterValue(newDateRange);
          onSubmit({
            ...widgetChanges,
            ...(newValue !== value ? { date_range: newValue } : {}),
          });
        }}
      />
      {ownWidgets.length > 0 && (
        <>
          <Divider />
          <Box px="lg" py="sm">
            <Stack w={0} miw="100%" gap={0}>
              <WidgetList widgets={ownWidgets} />
              <Group justify="flex-end">
                <Button
                  variant="filled"
                  onClick={() => onSubmit(widgetChanges)}
                >
                  {t`Apply`}
                </Button>
              </Group>
            </Stack>
          </Box>
        </>
      )}
    </>
  );
};

type DateRangeButtonProps = {
  /** A date filter in the format dashboard date filters use. */
  value: string;
  getWidgets?: DateRangeWidgetsGetter;
  /** Gets the date range, when it changed, and the widgets' changes. */
  onChange: (changes: SettingChanges) => void;
};

export const DateRangeButton = ({
  value,
  getWidgets,
  onChange,
}: DateRangeButtonProps) => {
  const [isOpened, setIsOpened] = useState(false);
  const dateRange = parseDateRange(value);

  return (
    <Popover opened={isOpened} position="bottom-end" onChange={setIsOpened}>
      <Popover.Target>
        <Button
          variant="default"
          leftSection={<Icon name="calendar" />}
          onClick={() => setIsOpened(!isOpened)}
        >
          {dateRange !== undefined
            ? getDateFilterDisplayName(dateRange)
            : value}
        </Button>
      </Popover.Target>
      <Popover.Dropdown>
        <DateRangeForm
          value={value}
          getWidgets={getWidgets}
          onSubmit={(changes) => {
            if (Object.keys(changes).length > 0) {
              onChange(changes);
            }
            setIsOpened(false);
          }}
        />
      </Popover.Dropdown>
    </Popover>
  );
};
