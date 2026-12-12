import { match } from "ts-pattern";

import { trackSimpleEvent } from "metabase/analytics";
import type {
  DataTestId,
  DataTestType,
  TestFixtureId,
} from "metabase-types/api";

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

export type TestFixtureActionResult = "success" | "failure";

export type TestFixtureImportFormat = "csv" | "json";

export function trackTestFixtureCreated({
  fixtureId,
  result,
}: {
  fixtureId: TestFixtureId | null;
  result: TestFixtureActionResult;
}) {
  trackSimpleEvent({
    event: "data_test_fixture_created",
    target_id: fixtureId,
    result,
  });
}

export function trackTestFixtureUpdated({
  fixtureId,
  result,
}: {
  fixtureId: TestFixtureId;
  result: TestFixtureActionResult;
}) {
  trackSimpleEvent({
    event: "data_test_fixture_updated",
    target_id: fixtureId,
    result,
  });
}

export function trackTestFixtureDeleted({
  fixtureId,
  result,
}: {
  fixtureId: TestFixtureId;
  result: TestFixtureActionResult;
}) {
  trackSimpleEvent({
    event: "data_test_fixture_deleted",
    target_id: fixtureId,
    result,
  });
}

export function trackTestFixtureImported({
  format,
  result,
}: {
  format: TestFixtureImportFormat;
  result: TestFixtureActionResult;
}) {
  trackSimpleEvent({
    event: "data_test_fixture_imported",
    event_detail: format,
    result,
  });
}
