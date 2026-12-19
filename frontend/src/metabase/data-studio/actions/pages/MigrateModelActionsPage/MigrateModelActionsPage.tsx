import { useDisclosure, useElementSize } from "@mantine/hooks";
import cx from "classnames";
import { t } from "ttag";

import { useSearchQuery } from "metabase/api";
import { Link } from "metabase/common/components/Link";
import { ListEmptyState } from "metabase/common/components/ListEmptyState";
import { ListErrorState } from "metabase/common/components/ListErrorState";
import { DataStudioBreadcrumbs } from "metabase/common/data-studio/components/DataStudioBreadcrumbs";
import { PaneHeader } from "metabase/common/data-studio/components/PaneHeader";
import { useLocation, useNavigate } from "metabase/router";
import { Box, Card, Flex, Stack, Text, Title } from "metabase/ui";
import * as Urls from "metabase/urls";
import type { WritebackActionId } from "metabase-types/api";

import { ActionSidebar } from "./ActionSidebar";
import { ActionTable } from "./ActionTable";
import S from "./MigrateModelActionsPage.module.css";
import { getModelActionResults, getParsedParams } from "./utils";

export function MigrateModelActionsPage() {
  const location = useLocation();
  const navigate = useNavigate();
  const { data, isLoading, error } = useSearchQuery({
    models: ["action"],
    context: "model-migration",
  });
  const { ref: containerRef, width: containerWidth } = useElementSize();
  const [isResizing, { open: startResizing, close: stopResizing }] =
    useDisclosure();
  const { actionId } = getParsedParams(location);
  const searchResults = getModelActionResults(data?.data ?? []);
  const isSelectedActionListed = searchResults.some(
    (result) => result.id === actionId,
  );

  const handleSelect = (id: WritebackActionId | undefined) => {
    navigate(Urls.dataStudioMigrateModelActions({ actionId: id }), {
      replace: true,
    });
  };

  return (
    <Flex
      className={cx({ [S.resizing]: isResizing })}
      ref={containerRef}
      h="100%"
      wrap="nowrap"
    >
      <Stack className={S.main} flex={1} px="3.5rem" pb="lg" gap="lg">
        <PageHeader />
        <Card flex="0 1 auto" mih={0} p={0} withBorder>
          {!isLoading && error != null ? (
            <ListErrorState error={error} />
          ) : !isLoading && searchResults.length === 0 ? (
            <ListEmptyState label={t`No model actions yet`} />
          ) : (
            <ActionTable
              searchResults={searchResults}
              isLoading={isLoading}
              onSelect={(result) => handleSelect(Number(result.id))}
            />
          )}
        </Card>
      </Stack>
      {actionId != null && isSelectedActionListed && (
        <ActionSidebar
          actionId={actionId}
          containerWidth={containerWidth}
          onResizeStart={startResizing}
          onResizeStop={stopResizing}
          onClose={() => handleSelect(undefined)}
        />
      )}
    </Flex>
  );
}

function PageHeader() {
  return (
    <Box>
      <PaneHeader
        breadcrumbs={
          <DataStudioBreadcrumbs>
            <Link to={Urls.dataStudioActions()}>{t`Data actions`}</Link>
            {t`Migrate model actions`}
          </DataStudioBreadcrumbs>
        }
      />
      <Title
        order={2}
        mb="sm"
      >{t`Move your model actions to data actions`}</Title>
      <Text maw="38rem" mb="xxl">
        {t`Data actions write to your database without a model, and live in folders of their own. We'll be gradually phasing out model actions in favor of data actions because they are easier to find, organize and reuse.`}
      </Text>
      <Title order={4}>{t`Pick an action to move`}</Title>
    </Box>
  );
}
