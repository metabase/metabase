import { trackSchemaEvent, trackSimpleEvent } from "metabase/analytics";
import {
  getRecordedTimelineEventsVisibility,
  isSameTimelineEventsVisibility,
} from "metabase/visualizations/lib/timeline-events-visibility";
import type Question from "metabase-lib/v1/Question";
import type { Card, VisualizationDisplay } from "metabase-types/api";

export const trackNewQuestionSaved = (
  draftQuestion: Question,
  createdQuestion: Question,
  isBasedOnExistingQuestion: boolean,
) => {
  trackSchemaEvent("question", {
    event: "new_question_saved",
    question_id: createdQuestion.id(),
    database_id: createdQuestion.databaseId(),
    visualization_type: createdQuestion.display(),
    type: draftQuestion.creationType(),
    method: isBasedOnExistingQuestion ? "existing_question" : "from_scratch",
  });
};

export const trackTurnIntoModelClicked = (question: Question) => {
  trackSchemaEvent("question", {
    event: "turn_into_model_clicked",
    question_id: question.id(),
  });
};

export const trackNotebookNativePreviewShown = (
  question: Question,
  isShown: boolean,
) => {
  trackSchemaEvent("question", {
    event: isShown
      ? "notebook_native_preview_shown"
      : "notebook_native_preview_hidden",
    // question_id is not nullable in the schema, and we cannot change it
    question_id: question.id() ?? 0,
  });
};

export const trackFirstNonTableChartGenerated = (
  display: VisualizationDisplay,
) => {
  trackSimpleEvent({
    event: "chart_generated",
    event_detail: display,
  });
};

export const trackCardBookmarkAdded = (card: Card) => {
  trackSimpleEvent({
    event: "bookmark_added",
    event_detail: card.type,
    triggered_from: "qb_action_panel",
  });
};

export type QuestionEventsPanelLocation = "footer" | "chart";

export const trackQuestionEventsPanelOpened = (
  location: QuestionEventsPanelLocation,
) => {
  trackSimpleEvent({
    event: "question_events_panel_opened",
    triggered_from: location,
  });
};

export const trackQuestionTimelineEventsSaved = (
  question: Question,
  originalQuestion?: Question,
) => {
  const visibility = getRecordedTimelineEventsVisibility(question.settings());
  const originalVisibility = getRecordedTimelineEventsVisibility(
    originalQuestion?.settings(),
  );
  const isVisibilityChanged =
    visibility != null &&
    (originalVisibility == null ||
      !isSameTimelineEventsVisibility(visibility, originalVisibility));

  if (isVisibilityChanged) {
    trackSimpleEvent({
      event: "question_timeline_events_saved",
      target_id: question.id(),
    });
  }
};

export type ModelIndexMigrationLinkTriggeredFrom = "model_index_alert";

export function trackModelIndexMigrationLinkClicked({
  triggeredFrom,
}: {
  triggeredFrom: ModelIndexMigrationLinkTriggeredFrom;
}) {
  trackSimpleEvent({
    event: "model_index_migration_link_clicked",
    triggered_from: triggeredFrom,
  });
}
