import { t } from "ttag";

import { Link } from "metabase/common/components/Link";
import { DataStudioBreadcrumbs } from "metabase/common/data-studio/components/DataStudioBreadcrumbs";
import { useCollectionPath } from "metabase/common/data-studio/hooks/use-collection-path/useCollectionPath";
import * as Urls from "metabase/urls";
import type { DataTestRun, Transform, TransformTest } from "metabase-types/api";

import type { DataTestTab } from "../../types";
import { DataTestHeader } from "../DataTestHeader";

type TransformTestHeaderProps = {
  transform: Transform;
  test: TransformTest;
  selectedTab: DataTestTab;
  run?: DataTestRun;
};

export function TransformTestHeader({
  transform,
  test,
  selectedTab,
  run,
}: TransformTestHeaderProps) {
  const { path, isLoadingPath } = useCollectionPath({
    collectionId: transform.collection_id,
    namespace: "transforms",
  });

  return (
    <DataTestHeader
      test={test}
      testUrl={Urls.transformTest(transform.id, test.id)}
      runsUrl={Urls.transformTestRuns(transform.id, test.id)}
      selectedTab={selectedTab}
      run={run}
      renderBreadcrumbs={(testBreadcrumbs) => (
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
          <Link to={Urls.transformTestList(transform.id)}>
            {transform.name}
          </Link>
          {testBreadcrumbs}
        </DataStudioBreadcrumbs>
      )}
      data-testid="transform-test-header"
    />
  );
}
