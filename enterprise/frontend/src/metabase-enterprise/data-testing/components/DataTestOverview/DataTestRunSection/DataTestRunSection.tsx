import type { ReactNode } from "react";
import { jt, t } from "ttag";

import { useGetDatabaseQuery } from "metabase/api";
import { ExternalLink } from "metabase/common/components/ExternalLink";
import { Link } from "metabase/common/components/Link";
import { TitleSection } from "metabase/common/data-studio/components/TitleSection";
import { useDocsUrl, useHasTokenFeature } from "metabase/common/hooks";
import { getUserIsAdmin } from "metabase/current-user";
import { useSelector } from "metabase/redux";
import { RunStatus } from "metabase/transforms/components/RunStatus";
import { Alert, Anchor, Group, Icon } from "metabase/ui";
import * as Urls from "metabase/urls";
import type {
  DataTestDatabaseRefusal,
  DataTestRun,
  DataTestType,
  DatabaseId,
} from "metabase-types/api";

import { getRunStatusInfo } from "../../../utils";

function isWritableConnectionRefusal(
  testType: DataTestType,
  refusal: DataTestDatabaseRefusal,
) {
  return (
    testType === "action" &&
    refusal.error_code === "action-test.shared-write-login"
  );
}

function WritableConnectionLink({ databaseId }: { databaseId: DatabaseId }) {
  const { data: database } = useGetDatabaseQuery({ id: databaseId });
  const link = (
    <Anchor
      key="link"
      component={Link}
      to={Urls.editDatabaseWritableConnection(databaseId)}
    >
      {t`Set up a writable connection`}
    </Anchor>
  );

  return database ? <>{jt`${link} for ${database.name}.`}</> : <>{link}.</>;
}

type DataTestRunSectionProps = {
  lastRun: Pick<DataTestRun, "status" | "end_time"> | null;
  label?: string;
  databaseRefusal?: DataTestDatabaseRefusal | null;
  description: string;
  neverRunMessage?: string;
  runsUrl: string;
  runButton: ReactNode;
  testType?: DataTestType;
};

export function DataTestRunSection({
  lastRun,
  label = t`Run this test`,
  databaseRefusal = null,
  description,
  neverRunMessage = t`This test hasn't been run before.`,
  runsUrl,
  runButton,
  testType,
}: DataTestRunSectionProps) {
  const isAdmin = useSelector(getUserIsAdmin);
  const hasWritableConnection = useHasTokenFeature("writable_connection");
  const isWritableRefusal =
    databaseRefusal !== null &&
    testType !== undefined &&
    isWritableConnectionRefusal(testType, databaseRefusal);
  const canSetUpWritableConnection =
    isAdmin && hasWritableConnection && isWritableRefusal;
  const { url: prerequisitesDocsUrl, showMetabaseLinks: showPrerequisites } =
    useDocsUrl("data-modeling/tools/tests", {
      anchor: "prerequisites-and-permissions-for-tests",
      utm: {
        utm_campaign: "data_testing",
        utm_content: "test_run-prerequisites",
      },
    });
  const {
    url: writableConnectionDocsUrl,
    showMetabaseLinks: showWritableConnection,
  } = useDocsUrl("databases/writable-connection", {
    utm: {
      utm_campaign: "data_testing",
      utm_content: "test_run-writable_connection",
    },
  });
  const docsUrl = isWritableRefusal
    ? writableConnectionDocsUrl
    : prerequisitesDocsUrl;
  const showMetabaseLinks = isWritableRefusal
    ? showWritableConnection
    : showPrerequisites;

  return (
    <TitleSection label={label} description={description}>
      {databaseRefusal !== null && (
        <Alert
          m="xl"
          mb={0}
          color="warning"
          icon={<Icon name="warning" />}
          data-testid="data-test-database-refusal"
        >
          {databaseRefusal.message}
          {canSetUpWritableConnection && (
            <>
              {" "}
              <WritableConnectionLink
                databaseId={databaseRefusal.database_id}
              />
            </>
          )}
          {showMetabaseLinks && (
            <>
              {" "}
              <ExternalLink href={docsUrl}>{t`Learn more`}</ExternalLink>
            </>
          )}
        </Alert>
      )}
      <Group p="xl" justify="space-between">
        <RunStatus
          run={getRunStatusInfo(lastRun)}
          neverRunMessage={neverRunMessage}
          runInfo={
            <Anchor component={Link} to={runsUrl} lh="inherit">
              {t`See all runs`}
            </Anchor>
          }
        />
        {runButton}
      </Group>
    </TitleSection>
  );
}
