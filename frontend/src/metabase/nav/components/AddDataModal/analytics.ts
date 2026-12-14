import { trackSimpleEvent } from "metabase/analytics";
import type { Engine } from "metabase-types/api";

import type { AddDataTab } from "./types";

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

export const trackCSVFileInputSelect = () =>
  trackSimpleEvent({
    event: "csv_upload_clicked",
    triggered_from: "add-data-modal",
  });

export const trackDatabaseSelect = (engine: Engine["driver-name"]) =>
  trackSimpleEvent({
    event: "database_setup_selected",
    event_detail: engine,
    triggered_from: "add-data-modal",
  });
