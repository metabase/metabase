import { t } from "ttag";

import { useSetting } from "metabase/settings";
import { DateTimePicker, Divider, Stack, Switch, Text } from "metabase/ui";

import {
  NOW_PICKER_FORMAT,
  getCurrentNow,
  getNowFromPickerValue,
  getNowPickerValue,
  getNowTimezone,
} from "./now";

type DataTestNowFieldProps = {
  now: string | null;
  note: string;
  onChange: (now: string | null) => void;
};

export function DataTestNowField({
  now,
  note,
  onChange,
}: DataTestNowFieldProps) {
  const systemTimezone = useSetting("system-timezone");
  const timezone = getNowTimezone(systemTimezone);
  const label = t`Use a fixed current time`;
  const isFixed = now !== null;

  return (
    <Stack gap="lg" component="section" aria-label={t`Current time`}>
      <Divider />
      <Stack gap="md">
        <Switch
          label={label}
          aria-label={label}
          description={t`Keep relative dates like “last 30 days” the same across test runs.`}
          checked={isFixed}
          onChange={(event) =>
            onChange(event.currentTarget.checked ? getCurrentNow() : null)
          }
        />
        {isFixed && (
          <Stack gap="xs" ps="2.75rem">
            <DateTimePicker
              aria-label={t`Current time`}
              w={260}
              maw="100%"
              withSeconds
              valueFormat={NOW_PICKER_FORMAT}
              value={getNowPickerValue(now, systemTimezone)}
              onChange={(value) => {
                const newNow =
                  value !== null
                    ? getNowFromPickerValue(value, systemTimezone)
                    : null;
                if (newNow !== null) {
                  onChange(newNow);
                }
              }}
            />
            <Text c="text-secondary" fz="sm">
              {t`In the ${timezone} timezone.`} {note}
            </Text>
          </Stack>
        )}
      </Stack>
    </Stack>
  );
}
