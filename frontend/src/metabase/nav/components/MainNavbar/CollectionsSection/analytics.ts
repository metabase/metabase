import { trackSimpleEvent } from "metabase/analytics";

export const trackNewCollectionFromNavInitiated = () =>
  trackSimpleEvent({
    event: "plus_button_clicked",
    triggered_from: "collection-nav",
  });
