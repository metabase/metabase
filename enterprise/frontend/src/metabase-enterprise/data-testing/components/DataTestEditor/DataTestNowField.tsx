import { t } from "ttag";

import { useSetting } from "metabase/settings";
import { Card, DateTimePicker, Group, Switch, Text } from "metabase/ui";

import {
  NOW_PICKER_FORMAT,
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
    <Card withBorder px="lg" py="sm">
      <Group gap="lg" mih={36} wrap="nowrap">
        <Switch
          label={t`Use a fixed current time`}
          checked={isFixed}
          onChange={(event) =>
            onChange(event.currentTarget.checked ? getCurrentNow() : null)
          }
        />
        {isFixed && (
          <Group gap="sm" wrap="nowrap">
            <DateTimePicker
              aria-label={t`Current time`}
              size="sm"
              w={220}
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
              {t`In the ${timezone} timezone.`}
            </Text>
          </Group>
        )}
      </Group>
    </Card>
  );
}
