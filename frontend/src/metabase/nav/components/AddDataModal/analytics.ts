import { trackSimpleEvent } from "metabase/analytics";

import type { AddDataTab } from "../../types";

const TAB_EVENTS = {
  db: "database_tab_clicked",
  csv: "csv_tab_clicked",
  gsheets: "sheets_tab_clicked",
} as const satisfies Record<AddDataTab, string>;

export const trackAddDataTabClicked = (tab: AddDataTab) =>
  trackSimpleEvent({
    event: TAB_EVENTS[tab],
    triggered_from: "add-data-modal",
  });
