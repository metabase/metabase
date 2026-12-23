import { c } from "ttag";

import { Badge } from "metabase/ui";

/** Marks the segment that new questions on a table start with. */
export function DefaultSegmentBadge() {
  return (
    <Badge variant="light" flex="0 0 auto">
      {c("Badge on the table's default segment").t`Default`}
    </Badge>
  );
}
