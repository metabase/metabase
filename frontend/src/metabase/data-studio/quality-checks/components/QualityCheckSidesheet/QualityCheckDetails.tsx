import { t } from "ttag";

import { DateTime } from "metabase/common/components/DateTime";
import {
  DetailsRow,
  DetailsTable,
  SidebarSection,
} from "metabase/common/components/DetailSidebar";
import { Text } from "metabase/ui";
import { EMPTY_CELL_PLACEHOLDER } from "metabase/utils/constants";

import type { QualityCheck } from "../../types";
import { getCheckStatus, getCheckTypeLabel, getLastRun } from "../../utils";
import { QualityCheckStatusBadge } from "../QualityCheckStatusBadge";

type QualityCheckDetailsProps = {
  check: QualityCheck;
};

export function QualityCheckDetails({ check }: QualityCheckDetailsProps) {
  const lastRun = getLastRun(check);

  return (
    <SidebarSection title={t`Details`}>
      <DetailsTable>
        <DetailsRow
          label={t`Last result`}
          value={<QualityCheckStatusBadge status={getCheckStatus(check)} />}
        />
        <DetailsRow
          label={t`Last run`}
          value={
            lastRun ? (
              <Text size="md" c="text-primary">
                <DateTime value={lastRun.started_at} />
              </Text>
            ) : (
              EMPTY_CELL_PLACEHOLDER
            )
          }
        />
        <DetailsRow label={t`Type`} value={getCheckTypeLabel(check.type)} />
        <DetailsRow label={t`Table`} value={check.table.display_name} bold />
        <DetailsRow label={t`Schema`} value={check.table.schema} />
        <DetailsRow label={t`Database`} value={check.table.database_name} />
        <DetailsRow
          label={t`Owner`}
          value={check.owner?.common_name ?? EMPTY_CELL_PLACEHOLDER}
        />
      </DetailsTable>
    </SidebarSection>
  );
}
