import { t } from "ttag";

import { useSetting } from "metabase/settings";
import { ErrorSection } from "metabase/transforms/components/ErrorSection";
import {
  TestRunDetail,
  type TestRunDetailProps,
  getTestExpectationAnchor,
} from "metabase/ui";
import { DataAppTestRunActions } from "metabase-enterprise/data-apps/data-studio/components/DataAppTestRunActions";
import type { DataTestRunDetail, DataTestType } from "metabase-types/api";

import { useTestLink } from "../../hooks/use-test-link";
import { getDataTestTypeDefinition } from "../../test-types";
import type { DataTestByType } from "../../types";
import { getRunInfo } from "../run-info";

import { getRunFinding } from "./findings";

type DataTestRunProps<K extends DataTestType> = {
  testType: K;
  test: DataTestByType[K];
  run: DataTestRunDetail;
};

export function DataTestRun<K extends DataTestType>({
  testType,
  test,
  run,
}: DataTestRunProps<K>) {
  const definition = getDataTestTypeDefinition(testType);
  const { getTestUrl } = definition.useTestUrls();
  const { SubjectLink } = definition;

  const systemTimezone = useSetting("system-timezone");
  const getLink = useTestLink();
  const testUrl = getTestUrl(test);
  const result = getRunResult(run, testUrl, getLink);

  return (
    <TestRunDetail
      title={t`Result`}
      infoTitle={t`Info`}
      info={getRunInfo(run, systemTimezone)}
      subject={<SubjectLink test={test} />}
      actions={
        <DataAppTestRunActions testType={testType} test={test} run={run} />
      }
      {...result}
    />
  );
}

function getRunResult(
  run: DataTestRunDetail,
  testUrl: string,
  getLink: ReturnType<typeof useTestLink>,
): Pick<TestRunDetailProps, "message" | "findings"> {
  if (!run.can_read_result || run.result === null) {
    return { message: getMissingResultMessage(run) };
  }
  if (!("expectations" in run.result)) {
    return { message: <ErrorSection run={run.result} showTitle={false} /> };
  }
  return {
    findings: run.result.expectations.map((expectation) => ({
      ...getRunFinding(expectation),
      ...getLink(`${testUrl}#${getTestExpectationAnchor(expectation.name)}`),
    })),
  };
}

function getMissingResultMessage(run: DataTestRunDetail) {
  if (run.status === "started") {
    return t`This run is still in progress.`;
  }
  if (!run.can_read_result) {
    return t`You don't have permission to see the result of this run.`;
  }
  return t`This run has no stored result.`;
}
