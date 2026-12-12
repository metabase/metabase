import { match } from "ts-pattern";

import { trackSimpleEvent } from "metabase/analytics";
import type { DataTestId, DataTestType } from "metabase-types/api";

export type DataTestRunTriggeredFrom =
  | "test_list"
  | "test_overview"
  | "test_runs";

export function trackDataTestTriggerManualRun({
  testType,
  testId,
  triggeredFrom,
}: {
  testType: DataTestType;
  testId: DataTestId;
  triggeredFrom: DataTestRunTriggeredFrom;
}) {
  match(testType)
    .with("transform", () =>
      trackSimpleEvent({
        event: "transform_test_trigger_manual_run",
        target_id: testId,
        triggered_from: triggeredFrom,
      }),
    )
    .with("card", "segment", "action", "measure", (eventDetail) =>
      trackSimpleEvent({
        event: "data_test_trigger_manual_run",
        event_detail: eventDetail,
        target_id: testId,
        triggered_from: triggeredFrom,
      }),
    )
    .exhaustive();
}

type DataTestEditResult = "success" | "failure";

export function trackDataTestSaved({
  testType,
  testId,
  isNew,
  result,
}: {
  testType: DataTestType;
  testId: DataTestId | null;
  isNew: boolean;
  result: DataTestEditResult;
}) {
  trackSimpleEvent({
    event: isNew ? "data_test_created" : "data_test_updated",
    event_detail: testType,
    target_id: testId,
    result,
  });
}

export function trackDataTestDeleted({
  testType,
  testId,
  result,
}: {
  testType: DataTestType;
  testId: DataTestId;
  result: DataTestEditResult;
}) {
  trackSimpleEvent({
    event: "data_test_deleted",
    event_detail: testType,
    target_id: testId,
    result,
  });
}
