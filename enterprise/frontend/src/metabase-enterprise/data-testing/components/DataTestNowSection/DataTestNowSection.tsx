import { t } from "ttag";

import { DataTestSection } from "metabase/common/data-studio/components/DataTestSection";
import { useSetting } from "metabase/settings";
import { Card, Group, Text } from "metabase/ui";

import { formatDataTestNow } from "../../utils";

type DataTestNowSectionProps = {
  readonly description: string;
  readonly now: string | null;
};

export function DataTestNowSection({
  description,
  now,
}: DataTestNowSectionProps) {
  const systemTimezone = useSetting("system-timezone");

  if (now == null) {
    return null;
  }

  const { time, timezone } = formatDataTestNow(now, systemTimezone);

  return (
    <DataTestSection label={t`Current time`} description={description}>
      <Card withBorder px="lg" py="md">
        <Group gap="sm">
          <Text>{time}</Text>
          {timezone != null && <Text c="text-secondary">{timezone}</Text>}
        </Group>
      </Card>
    </DataTestSection>
  );
}
