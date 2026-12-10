import { t } from "ttag";

import { useSetting } from "metabase/settings";
import { Card, Group, Text } from "metabase/ui";

import { formatDataTestRunTime, formatDataTestTimezone } from "../../utils";
import { DataTestSection } from "../DataTestSection";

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

  const timezone = formatDataTestTimezone(now, systemTimezone);

  return (
    <DataTestSection label={t`Current time`} description={description}>
      <Card withBorder px="lg" py="md">
        <Group gap="sm">
          <Text>{formatDataTestRunTime(now, systemTimezone)}</Text>
          {timezone != null && <Text c="text-secondary">{timezone}</Text>}
        </Group>
      </Card>
    </DataTestSection>
  );
}
