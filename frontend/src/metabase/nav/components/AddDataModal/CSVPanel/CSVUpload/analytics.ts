import { trackSimpleEvent } from "metabase/analytics";

export const trackCSVFileInputSelect = () =>
  trackSimpleEvent({
    event: "csv_upload_clicked",
    triggered_from: "add-data-modal",
  });
