import { t } from "ttag";

import { useSetting } from "metabase/settings";
import { Card, Text } from "metabase/ui";

import { formatDataTestRunTime } from "../../utils";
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

  return (
    <DataTestSection label={t`Current time`} description={description}>
      <Card withBorder px="lg" py="md">
        <Text>{formatDataTestRunTime(now, systemTimezone)}</Text>
      </Card>
    </DataTestSection>
  );
}
