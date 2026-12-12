import type { ReactNode } from "react";
import { t } from "ttag";

import { Link } from "metabase/common/components/Link";
import {
  type PillTab,
  PillTabNavigation,
} from "metabase/common/components/PillTabNavigation";
import { DataStudioBreadcrumbs } from "metabase/common/data-studio/components/DataStudioBreadcrumbs";
import {
  PaneHeader,
  PanelHeaderTitle,
} from "metabase/common/data-studio/components/PaneHeader";
import { useCollectionPath } from "metabase/common/data-studio/hooks/use-collection-path/useCollectionPath";
import * as Urls from "metabase/urls";
import type { DataTestRun, Transform, TransformTest } from "metabase-types/api";

import { DataTestActionsMenu } from "../DataTestActionsMenu";
import {
  DataTestRunTitle,
  getDataTestRunBreadcrumbs,
} from "../DataTestRunTitle";

type TransformTestHeaderProps = {
  transform: Transform;
  test: TransformTest;
  run?: DataTestRun;
};

export function TransformTestHeader({
  transform,
  test,
  run,
}: TransformTestHeaderProps) {
  const runsUrl = Urls.transformTestRuns(transform.id, test.id);
  const tabs: PillTab[] = [
    {
      label: t`Overview`,
      to: Urls.transformTest(transform.id, test.id),
    },
    {
      label: t`Runs`,
      to: runsUrl,
      isSelected: (pathname: string) => pathname.startsWith(runsUrl),
    },
  ];

  return (
    <PaneHeader
      title={
        <PanelHeaderTitle>
          {run !== undefined ? (
            <DataTestRunTitle startTime={run.start_time} />
          ) : (
            test.name
          )}
        </PanelHeaderTitle>
      }
      icon="test_tube"
      tabs={run === undefined ? <PillTabNavigation tabs={tabs} /> : undefined}
      actions={
        run === undefined ? (
          <DataTestActionsMenu testType="transform" test={test} />
        ) : undefined
      }
      breadcrumbs={
        <TransformTestBreadcrumbs transform={transform}>
          {run !== undefined
            ? getDataTestRunBreadcrumbs({
                testName: test.name,
                testUrl: Urls.transformTest(transform.id, test.id),
                runsUrl,
                run,
              })
            : test.name}
        </TransformTestBreadcrumbs>
      }
      data-testid="transform-test-header"
    />
  );
}

type TransformTestBreadcrumbsProps = {
  transform: Transform;
  children: ReactNode;
};

export function TransformTestBreadcrumbs({
  transform,
  children,
}: TransformTestBreadcrumbsProps) {
  const { path, isLoadingPath } = useCollectionPath({
    collectionId: transform.collection_id,
    namespace: "transforms",
  });

  return (
    <DataStudioBreadcrumbs loading={isLoadingPath}>
      <Link to={Urls.transformList()}>{t`Data transformation`}</Link>
      {path?.map((folder) => (
        <Link
          key={folder.id}
          to={`${Urls.transformList()}?collectionId=${folder.id}`}
        >
          {folder.name}
        </Link>
      ))}
      <Link to={Urls.transformTestList(transform.id)}>{transform.name}</Link>
      {children}
    </DataStudioBreadcrumbs>
  );
}
