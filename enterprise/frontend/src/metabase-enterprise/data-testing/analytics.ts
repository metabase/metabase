import { match } from "ts-pattern";

import { trackSimpleEvent } from "metabase/analytics";
import type { DataTestId, DataTestType, TestSuiteId } from "metabase-types/api";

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

export type DataTestSuiteRunTriggeredFrom = "suite_overview" | "suite_runs";

export function trackDataTestSuiteTriggerManualRun({
  suiteId,
  triggeredFrom,
}: {
  suiteId: TestSuiteId;
  triggeredFrom: DataTestSuiteRunTriggeredFrom;
}) {
  trackSimpleEvent({
    event: "data_test_suite_trigger_manual_run",
    target_id: suiteId,
    triggered_from: triggeredFrom,
  });
}
