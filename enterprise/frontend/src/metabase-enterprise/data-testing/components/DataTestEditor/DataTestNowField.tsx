import { t } from "ttag";

import { useSetting } from "metabase/settings";
import {
  DateTimePicker,
  Divider,
  Group,
  Icon,
  Stack,
  Text,
  Title,
} from "metabase/ui";

import {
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
  const label = t`Current time`;

  return (
    <Stack gap="lg" component="section" aria-label={label}>
      <Divider />
      <Group justify="space-between">
        <Stack gap="xs" flex="1 1 17rem">
          <Title order={4}>{label}</Title>
          <Text c="text-secondary">{note}</Text>
        </Stack>
        <Group gap="sm">
          <DateTimePicker
            aria-label={label}
            placeholder={t`When the test runs`}
            styles={{
              placeholder: { color: "var(--mb-color-text-secondary)" },
            }}
            leftSection={<Icon name="calendar" size={16} />}
            clearable
            clearButtonProps={{
              "aria-label": t`Clear fixed time`,
              style: { color: "var(--mb-color-text-secondary)" },
            }}
            submitButtonProps={{ "aria-label": t`Apply time` }}
            w="17rem"
            maw="100%"
            withSeconds
            valueFormat="MMM D, YYYY, HH:mm:ss"
            value={now === null ? null : getNowPickerValue(now, timezone)}
            onChange={(value) => {
              if (value === null) {
                onChange(null);
                return;
              }
              const instant = getNowFromPickerValue(value, timezone);
              if (instant !== null) {
                onChange(instant);
              }
            }}
          />
          <Text c="text-secondary" fz="sm">
            {timezone}
          </Text>
        </Group>
      </Group>
    </Stack>
  );
}
