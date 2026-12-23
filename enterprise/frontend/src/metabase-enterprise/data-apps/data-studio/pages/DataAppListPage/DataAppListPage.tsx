import { useEffect, useState } from "react";
import { t } from "ttag";

import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import {
  LoadingSkeleton,
  MeasuredSkeleton,
  SkeletonSwap,
  useRememberedEmptiness,
} from "metabase/common/components/Skeletons";
import { DataStudioBreadcrumbs } from "metabase/common/data-studio/components/DataStudioBreadcrumbs";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import { PaneHeader } from "metabase/common/data-studio/components/PaneHeader";
import {
  Card,
  Flex,
  Icon,
  Stack,
  TextInput,
  TreeTableSkeleton,
} from "metabase/ui";
import { useListDataAppsQuery } from "metabase-enterprise/api";

import { DataAppGuideCard } from "../../../guide/DataAppGuideCard";

import { DataAppBuildGuide } from "./DataAppBuildGuide";
import { DataAppTable } from "./DataAppTable";

export function DataAppListPage() {
  const [searchQuery, setSearchQuery] = useState("");
  const { data: apps = [], isLoading, error } = useListDataAppsQuery();
  const { wasEmpty, rememberEmptiness } = useRememberedEmptiness();

  useEffect(() => {
    if (!isLoading && !error) {
      rememberEmptiness(apps.length === 0);
    }
  }, [isLoading, error, apps.length, rememberEmptiness]);

  if (error) {
    return <LoadingAndErrorWrapper loading={false} error={error} />;
  }

  const searchInput = (
    <TextInput
      placeholder={t`Search...`}
      leftSection={<Icon name="search" />}
      bdrs="sm"
      value={searchQuery}
      onChange={(event) => setSearchQuery(event.target.value)}
    />
  );

  return (
    <PageContainer data-testid="data-app-list" gap={0}>
      <PaneHeader
        breadcrumbs={
          <DataStudioBreadcrumbs>{t`Data apps`}</DataStudioBreadcrumbs>
        }
      />
      <SkeletonSwap
        loading={isLoading}
        skeleton={
          wasEmpty ? (
            <MeasuredSkeleton>
              <DataAppGuideCard />
            </MeasuredSkeleton>
          ) : (
            <LoadingSkeleton style={{ overflow: "hidden" }}>
              {searchInput}
              <Flex direction="column" flex={1} mih={0}>
                <Card withBorder p={0}>
                  <TreeTableSkeleton
                    columnWidths={[0.3, 0.3, 0.15, 0.2, 0.05]}
                  />
                </Card>
              </Flex>
            </LoadingSkeleton>
          )
        }
      >
        {apps.length === 0 ? (
          <DataAppGuideCard />
        ) : (
          <Stack style={{ overflow: "hidden" }}>
            <DataAppBuildGuide />
            {searchInput}
            <Flex direction="column" flex={1} mih={0}>
              <Card withBorder p={0}>
                <DataAppTable
                  apps={apps}
                  searchQuery={searchQuery}
                  onSearchQueryChange={setSearchQuery}
                />
              </Card>
            </Flex>
          </Stack>
        )}
      </SkeletonSwap>
    </PageContainer>
  );
}
