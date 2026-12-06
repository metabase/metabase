import { useCallback, useState } from "react";
import { t } from "ttag";

import { CronExpressionInput } from "metabase/common/components/CronExpressioInput";
import { ScheduleTimezone } from "metabase/common/components/Schedule/components";
import { useSetting } from "metabase/settings";
import { Group, Select, Stack, Text } from "metabase/ui";
import { formatCronExpressionForUI } from "metabase/utils/cron";

interface ModelCachingScheduleWidgetProps {
  value: string;
  options: Array<{ value: string; label: string }>;
  onChange: (value: string) => void;
}

const DEFAULT_CUSTOM_SCHEDULE = "0 * * * ?";

function isCustomSchedule(
  value: string,
  options: Array<{ value: string; label: string }>,
) {
  const defaultSchedules = options.map((o) => o.value);
  return !defaultSchedules.includes(value);
}

export const ModelCachingScheduleWidget = ({
  value,
  options,
  onChange,
}: ModelCachingScheduleWidgetProps) => {
  const timezone = useSetting("report-timezone-long");
  const [isCustom, setCustom] = useState(isCustomSchedule(value, options));
  const [customCronSchedule, setCustomCronSchedule] = useState<string>(
    // We don't allow to specify the "year" component, but it's present in the value
    // So we need to cut it visually to avoid confusion
    isCustom ? formatCronExpressionForUI(value) : "",
  );

  const handleScheduleChange = useCallback(
    (nextValue: string) => {
      if (nextValue === "custom") {
        setCustom(true);
        setCustomCronSchedule(DEFAULT_CUSTOM_SCHEDULE);
        onChange(`0 ${DEFAULT_CUSTOM_SCHEDULE} *`);
      } else {
        setCustom(false);
        setCustomCronSchedule("");
        onChange(nextValue);
      }
    },
    [onChange],
  );

  return (
    <Stack gap={0}>
      <Group align="start">
        <Stack gap={0}>
          <Text fz="0.75rem" fw="700">{t`Refresh models every…`}</Text>
          <Group gap="sm">
            <Select
              w={120}
              size="md"
              value={isCustom ? "custom" : value}
              onChange={handleScheduleChange}
              data={options}
            />
            <ScheduleTimezone timezone={timezone} />
          </Group>
        </Stack>
        {isCustom && customCronSchedule !== undefined && (
          <CronExpressionInput
            value={customCronSchedule}
            getExplainMessage={(cronExplanation) =>
              t`We will refresh your models ${cronExplanation}`
            }
            onChange={setCustomCronSchedule}
            onBlurChange={onChange}
          />
        )}
      </Group>
    </Stack>
  );
};
