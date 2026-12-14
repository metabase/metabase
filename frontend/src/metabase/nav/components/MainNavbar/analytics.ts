import { trackSimpleEvent } from "metabase/analytics";

export const trackAddDataModalOpened = (
  from: "getting-started" | "left-nav",
) => {
  trackSimpleEvent({
    event: "data_add_modal_opened",
    triggered_from: from,
  });
};
