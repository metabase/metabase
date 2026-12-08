import { t } from "ttag";

import { Card, Text } from "metabase/ui";

import { formatDataTestNow } from "../../utils";
import { DataTestSection } from "../DataTestSection";

type DataTestNowSectionProps = {
  readonly now: string | null;
};

export function DataTestNowSection({ now }: DataTestNowSectionProps) {
  if (now == null) {
    return null;
  }

  return (
    <DataTestSection
      label={t`Current time`}
      description={t`Relative dates, such as "last 30 days", count from this time instead of the real current time.`}
    >
      <Card withBorder px="lg" py="md">
        <Text>{formatDataTestNow(now)}</Text>
      </Card>
    </DataTestSection>
  );
}
