import { trackSimpleEvent } from "metabase/analytics";
import type { Engine } from "metabase-types/api";

export const trackDatabaseSelect = (engine: Engine["driver-name"]) =>
  trackSimpleEvent({
    event: "database_setup_selected",
    event_detail: engine,
    triggered_from: "add-data-modal",
  });
