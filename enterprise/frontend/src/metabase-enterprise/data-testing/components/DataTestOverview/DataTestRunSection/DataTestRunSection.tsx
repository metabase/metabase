import type { ReactNode } from "react";
import { jt, t } from "ttag";

import { useGetDatabaseQuery } from "metabase/api";
import { Link } from "metabase/common/components/Link";
import { TitleSection } from "metabase/common/data-studio/components/TitleSection";
import { useHasTokenFeature } from "metabase/common/hooks";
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
  return refusal["error-code"] === `${testType}-test.shared-write-login`;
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
  lastRun: DataTestRun | null;
  databaseRefusal: DataTestDatabaseRefusal | null;
  description: string;
  runsUrl: string;
  runButton: ReactNode;
  testType: DataTestType;
};

export function DataTestRunSection({
  lastRun,
  databaseRefusal,
  description,
  runsUrl,
  runButton,
  testType,
}: DataTestRunSectionProps) {
  const isAdmin = useSelector(getUserIsAdmin);
  const hasWritableConnection = useHasTokenFeature("writable_connection");
  const canSetUpWritableConnection =
    isAdmin &&
    hasWritableConnection &&
    databaseRefusal !== null &&
    isWritableConnectionRefusal(testType, databaseRefusal);

  return (
    <TitleSection label={t`Run this test`} description={description}>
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
                databaseId={databaseRefusal["database-id"]}
              />
            </>
          )}
        </Alert>
      )}
      <Group p="xl" justify="space-between">
        <RunStatus
          run={getRunStatusInfo(lastRun)}
          neverRunMessage={t`This test hasn't been run before.`}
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
