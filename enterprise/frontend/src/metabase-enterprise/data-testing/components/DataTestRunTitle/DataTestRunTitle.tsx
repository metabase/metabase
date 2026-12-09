import { t } from "ttag";

import { Link } from "metabase/common/components/Link";
import { useSetting } from "metabase/settings";
import type { DataTestRun } from "metabase-types/api";

import { formatDataTestRunTime } from "../../utils";

type DataTestRunTitleProps = {
  startTime: DataTestRun["start_time"];
};

export function DataTestRunTitle({ startTime }: DataTestRunTitleProps) {
  const systemTimezone = useSetting("system-timezone");
  const formattedStartTime = formatDataTestRunTime(startTime, systemTimezone);

  return <span>{t`Run from ${formattedStartTime}`}</span>;
}

type DataTestRunBreadcrumbsOpts = {
  testName: string;
  testUrl: string;
  runsUrl: string;
  run: Pick<DataTestRun, "start_time">;
};

export function getDataTestRunBreadcrumbs({
  testName,
  testUrl,
  runsUrl,
  run,
}: DataTestRunBreadcrumbsOpts) {
  return [
    <Link key="test" to={testUrl}>
      {testName}
    </Link>,
    <Link key="runs" to={runsUrl}>{t`Runs`}</Link>,
    <span key="run">
      <DataTestRunTitle startTime={run.start_time} />
    </span>,
  ];
}
