import { trackSimpleEvent } from "metabase/analytics";

export const trackNewCollectionFromNavInitiated = () =>
  trackSimpleEvent({
    event: "plus_button_clicked",
    triggered_from: "collection-nav",
  });

export const trackAddDataModalOpened = (
  from: "getting-started" | "left-nav",
) => {
  trackSimpleEvent({
    event: "data_add_modal_opened",
    triggered_from: from,
  });
};
