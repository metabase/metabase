import { Stack } from "metabase/ui";
// PROTOTYPE: the side panel of the table's page in Data Studio, as it is.
// It lives in the enterprise code, and its links lead into Data Studio.
import { DescriptionSection } from "metabase-enterprise/data-studio/library/tables/pages/TableOverviewPage/TableOverview/DescriptionSection";
import type { Table } from "metabase-types/api";

import S from "./PublishedTableAbout.module.css";

interface PublishedTableAboutProps {
  table: Table;
}

/** Sits against the right edge of the card beside it, as one surface. */
export function PublishedTableAbout({ table }: PublishedTableAboutProps) {
  return (
    <Stack flex="0 0 360px" className={S.panel}>
      <DescriptionSection table={table} />
    </Stack>
  );
}
