import { useSetting } from "metabase/settings";
import { TestCurrentTime } from "metabase/ui";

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

  return (
    <TestCurrentTime
      {...formatDataTestNow(now, systemTimezone)}
      description={description}
    />
  );
}
