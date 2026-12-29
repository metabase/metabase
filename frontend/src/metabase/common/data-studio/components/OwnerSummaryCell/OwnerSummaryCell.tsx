import { msgid, ngettext } from "ttag";

import {
  type OwnerCounts,
  getNoOwnerLabel,
} from "metabase/common/data-studio/utils/owners";
import { Text } from "metabase/ui";

import { EmptyCell } from "../EmptyCell";
import { SummaryTooltip, type SummaryTooltipRow } from "../SummaryTooltip";

const MAX_LISTED_OWNERS = 6;

type OwnerSummaryCellProps = OwnerCounts;

/**
 * The number of owners of the items below a row, with each owner's item count
 * on hover. Says "None" when no item has an owner.
 */
export function OwnerSummaryCell({
  owners,
  unownedCount,
}: OwnerSummaryCellProps) {
  if (owners.length === 0) {
    return <EmptyCell>{getNoOwnerLabel()}</EmptyCell>;
  }

  const ownerCount = owners.length;
  return (
    <SummaryTooltip rows={getTooltipRows({ owners, unownedCount })}>
      <Text component="span" fz="inherit" lh="inherit" c="inherit" truncate>
        {ngettext(
          msgid`${ownerCount} owner`,
          `${ownerCount} owners`,
          ownerCount,
        )}
      </Text>
    </SummaryTooltip>
  );
}

function getTooltipRows({
  owners,
  unownedCount,
}: OwnerCounts): SummaryTooltipRow[] {
  const listedOwners = owners.slice(0, MAX_LISTED_OWNERS);
  const unlistedOwners = owners.slice(MAX_LISTED_OWNERS);
  const rows: SummaryTooltipRow[] = listedOwners.map((owner) => ({
    key: owner.key,
    label: owner.name,
    value: owner.itemCount,
  }));

  if (unlistedOwners.length > 0) {
    const unlistedCount = unlistedOwners.length;
    rows.push({
      key: "unlisted",
      label: ngettext(
        msgid`${unlistedCount} more owner`,
        `${unlistedCount} more owners`,
        unlistedCount,
      ),
      value: unlistedOwners.reduce((sum, owner) => sum + owner.itemCount, 0),
    });
  }
  if (unownedCount > 0) {
    rows.push({
      key: "unowned",
      label: getNoOwnerLabel(),
      value: unownedCount,
    });
  }
  return rows;
}
