import { t } from "ttag";

import { Link } from "metabase/common/components/Link";
import { useSetting } from "metabase/settings";
import type { DataTestRun } from "metabase-types/api";

import { formatDataTestRunTime } from "../../utils";

type DataTestRunTitleProps = {
  run: DataTestRun;
};

export function DataTestRunTitle({ run }: DataTestRunTitleProps) {
  const systemTimezone = useSetting("system-timezone");
  const startTime = formatDataTestRunTime(run.start_time, systemTimezone);

  return <span>{t`Run from ${startTime}`}</span>;
}

type DataTestRunBreadcrumbsOpts = {
  testName: string;
  testUrl: string;
  runsUrl: string;
  run: DataTestRun;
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
      <DataTestRunTitle run={run} />
    </span>,
  ];
}
