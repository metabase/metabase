import { trackSimpleEvent } from "metabase/analytics";
import type Question from "metabase-lib/v1/Question";

export type FilterBarOpenedTriggeredFrom =
  | "filter_button"
  | "keyboard_shortcut";

export const trackFilterBarOpened = (
  question: Question,
  triggeredFrom: FilterBarOpenedTriggeredFrom,
) => {
  trackSimpleEvent({
    event: "filter_bar_opened",
    triggered_from: triggeredFrom,
    target_id: question.isSaved() ? question.id() : null,
  });
};
