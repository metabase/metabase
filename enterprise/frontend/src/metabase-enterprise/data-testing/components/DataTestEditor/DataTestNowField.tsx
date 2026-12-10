import { t } from "ttag";

import { useSetting } from "metabase/settings";
import { Card, DateTimePicker, Stack, Switch, Text } from "metabase/ui";

import {
  getCurrentNow,
  getNowFromPickerValue,
  getNowPickerValue,
  getNowTimezone,
} from "./now";

type DataTestNowFieldProps = {
  now: string | null;
  onChange: (now: string | null) => void;
};

export function DataTestNowField({ now, onChange }: DataTestNowFieldProps) {
  const systemTimezone = useSetting("system-timezone");
  const timezone = getNowTimezone(systemTimezone);
  const isFixed = now !== null;

  return (
    <Card withBorder px="lg" py="md">
      <Stack gap="md">
        <Switch
          label={t`Use a fixed current time`}
          checked={isFixed}
          onChange={(event) =>
            onChange(
              event.currentTarget.checked
                ? getCurrentNow(systemTimezone)
                : null,
            )
          }
        />
        {isFixed && (
          <Stack gap="xs">
            <DateTimePicker
              label={t`Current time`}
              withSeconds
              valueFormat="YYYY-MM-DD HH:mm:ss"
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
              {t`In the ${timezone} time zone.`}
            </Text>
          </Stack>
        )}
      </Stack>
    </Card>
  );
}
