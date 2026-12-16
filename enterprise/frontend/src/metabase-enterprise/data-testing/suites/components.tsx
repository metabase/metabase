import { type ReactNode, useMemo } from "react";
import { t } from "ttag";

import { EntityIdCopyButton } from "metabase/common/components/EntityIdFooter";
import { Link } from "metabase/common/components/Link";
import { DataStudioBreadcrumbs } from "metabase/common/data-studio/components/DataStudioBreadcrumbs";
import { useMetadataToasts } from "metabase/common/hooks";
import { RunButton } from "metabase/transforms/components/RunButton";
import { Ellipsified, Group, Text } from "metabase/ui";
import * as Urls from "metabase/urls";
import { useRunTestSuiteMutation } from "metabase-enterprise/api";
import type {
  DataTestType,
  ReadableTestSuiteMember,
  TestSuite,
  TestSuiteMember,
  TestSuiteRun,
} from "metabase-types/api";
import { isDataTestType } from "metabase-types/guards";

import {
  type DataTestSuiteRunTriggeredFrom,
  trackDataTestSuiteTriggerManualRun,
} from "../analytics";
import { DataTestHeader } from "../components/DataTestHeader";
import { getDataTestTypeDefinition } from "../test-types";
import type { DataTestTab } from "../types";
import { getRunStatusInfo } from "../utils";

import type {
  SuiteCatalogTest,
  SuiteCatalogTestOf,
} from "./use-suite-test-catalog";
import { getSuiteRunErrorMessage } from "./utils";

type SuiteHeaderProps = {
  suite: TestSuite;
  selectedTab: DataTestTab;
  run?: TestSuiteRun;
  menu?: ReactNode;
};

export function SuiteHeader({
  suite,
  selectedTab,
  run,
  menu,
}: SuiteHeaderProps) {
  return (
    <DataTestHeader
      test={suite}
      testUrl={Urls.dataStudioTestSuite(suite.id)}
      runsUrl={Urls.dataStudioTestSuiteRuns(suite.id)}
      selectedTab={selectedTab}
      run={run}
      menu={menu}
      actions={
        run === undefined ? (
          <SuiteEntityId entityId={suite.entity_id} />
        ) : undefined
      }
      renderBreadcrumbs={(suiteBreadcrumbs) => (
        <DataStudioBreadcrumbs>
          <Link to={Urls.dataStudioTestSuites()}>{t`Test suites`}</Link>
          {suiteBreadcrumbs}
        </DataStudioBreadcrumbs>
      )}
      data-testid="test-suite-header"
    />
  );
}

function SuiteEntityId({ entityId }: { entityId: TestSuite["entity_id"] }) {
  return (
    <Group gap="sm" align="center" wrap="nowrap">
      <Text size="sm" lh="1rem" c="text-secondary">{t`Entity ID`}</Text>
      <EntityIdCopyButton entityId={entityId} />
    </Group>
  );
}

type RunSuiteButtonProps = {
  suite: TestSuite;
  triggeredFrom: DataTestSuiteRunTriggeredFrom;
};

export function RunSuiteButton({ suite, triggeredFrom }: RunSuiteButtonProps) {
  const [runSuite, { isLoading }] = useRunTestSuiteMutation({
    fixedCacheKey: `run-test-suite-${suite.id}`,
  });
  const run = useMemo(() => getRunStatusInfo(suite.last_run), [suite.last_run]);
  const { sendErrorToast } = useMetadataToasts();

  const handleRun = async () => {
    trackDataTestSuiteTriggerManualRun({ suiteId: suite.id, triggeredFrom });
    const { error } = await runSuite(suite.id);
    if (error) {
      sendErrorToast(getSuiteRunErrorMessage(error));
    }
  };

  return (
    <RunButton
      id={suite.id}
      run={run}
      isLoading={isLoading}
      isDisabled={suite.members.length === 0}
      isMetered={suite.members.some(
        (member) => member.test_type === "transform",
      )}
      onRun={handleRun}
    />
  );
}

export function SuiteTestSubject({
  member,
}: {
  member: TestSuiteMember | undefined;
}) {
  return member?.status === "readable" ? <SubjectName member={member} /> : null;
}

function SubjectName({ member }: { member: ReadableTestSuiteMember }) {
  if (!isDataTestType(member.test_type)) {
    return null;
  }
  return <DataTestSubjectName member={member} testType={member.test_type} />;
}

function DataTestSubjectName({
  member,
  testType,
}: {
  member: ReadableTestSuiteMember;
  testType: DataTestType;
}) {
  const name = getDataTestTypeDefinition(testType).useSubjectName(
    member.subject_id,
  );
  return name !== undefined ? <Ellipsified>{name}</Ellipsified> : null;
}

export function CatalogTestSubject({
  catalogTest,
}: {
  catalogTest: SuiteCatalogTest;
}) {
  return <CatalogTestSubjectName catalogTest={catalogTest} />;
}

function CatalogTestSubjectName<K extends DataTestType>({
  catalogTest,
}: {
  catalogTest: SuiteCatalogTestOf<K>;
}) {
  const definition = getDataTestTypeDefinition(catalogTest.testType);
  const name = definition.useSubjectName(
    definition.getSubjectId(catalogTest.test),
  );
  return name !== undefined ? <Ellipsified>{name}</Ellipsified> : null;
}
