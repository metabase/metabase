import { trackSimpleEvent } from "metabase/analytics";
import type * as Lib from "metabase-lib";

export type CustomExpressionLocation =
  | "notebook_custom_column"
  | "notebook_filter"
  | "notebook_summary"
  | "question_header_filter";

export type CustomExpressionMode = "ai" | "code";

export type CustomExpressionOrigin = "manual" | "ai_generated" | "ai_edited";

type RenamedEventDetail = "new" | "existing";

type AiGenerationEventDetail = "generate" | "revise";

export type AiGenerationResult =
  | "success"
  | "invalid"
  | "failure"
  | "cancelled";

type SidebarOpenedEventDetail = "button" | "autocomplete";

type SqlConversionResult = "converted" | "accepted" | "rejected";

const NOTEBOOK_LOCATIONS: Record<Lib.ExpressionMode, CustomExpressionLocation> =
  {
    expression: "notebook_custom_column",
    filter: "notebook_filter",
    aggregation: "notebook_summary",
  };

export const getNotebookLocation = (
  expressionMode: Lib.ExpressionMode,
): CustomExpressionLocation => NOTEBOOK_LOCATIONS[expressionMode];

export const trackEditorOpened = (
  location: CustomExpressionLocation,
  isNewClause: boolean,
) => {
  trackSimpleEvent({
    event: "custom_expression_editor_opened",
    triggered_from: location,
    event_detail: isNewClause ? "new" : "edit",
  });
};

export const trackModeSwitched = (
  location: CustomExpressionLocation,
  mode: CustomExpressionMode,
) => {
  trackSimpleEvent({
    event: "custom_expression_mode_switched",
    triggered_from: location,
    event_detail: mode,
  });
};

export const trackExpressionApplied = (
  location: CustomExpressionLocation,
  origin: CustomExpressionOrigin,
) => {
  trackSimpleEvent({
    event: "custom_expression_applied",
    triggered_from: location,
    event_detail: origin,
  });
};

export const trackChangesDiscarded = (
  location: CustomExpressionLocation,
  isNewClause: boolean,
) => {
  trackSimpleEvent({
    event: "custom_expression_changes_discarded",
    triggered_from: location,
    event_detail: isNewClause ? "new" : "edit",
  });
};

export const trackExpressionRenamed = (
  location: CustomExpressionLocation,
  detail: RenamedEventDetail,
) => {
  trackSimpleEvent({
    event: "custom_expression_renamed",
    triggered_from: location,
    event_detail: detail,
  });
};

export const trackAiGenerationCompleted = ({
  location,
  detail,
  result,
  durationMs,
}: {
  location: CustomExpressionLocation;
  detail: AiGenerationEventDetail;
  result: AiGenerationResult;
  durationMs: number;
}) => {
  trackSimpleEvent({
    event: "custom_expression_ai_generation_completed",
    triggered_from: location,
    event_detail: detail,
    result,
    duration_ms: durationMs,
  });
};

export const trackSidebarOpened = (
  location: CustomExpressionLocation,
  detail: SidebarOpenedEventDetail,
) => {
  trackSimpleEvent({
    event: "custom_expression_sidebar_opened",
    triggered_from: location,
    event_detail: detail,
  });
};

export const trackSnippetInserted = (location: CustomExpressionLocation) => {
  trackSimpleEvent({
    event: "custom_expression_snippet_inserted",
    triggered_from: location,
  });
};

export const trackSqlConversionOffered = (
  location: CustomExpressionLocation,
) => {
  trackSimpleEvent({
    event: "custom_expression_sql_conversion_offered",
    triggered_from: location,
  });
};

export const trackSqlConversionCompleted = (
  location: CustomExpressionLocation,
  result: SqlConversionResult,
) => {
  trackSimpleEvent({
    event: "custom_expression_sql_conversion_completed",
    triggered_from: location,
    result,
  });
};
