import { useDisclosure, useElementSize } from "@mantine/hooks";
import cx from "classnames";
import { t } from "ttag";

import { useListActionsQuery } from "metabase/api";
import { ListEmptyState } from "metabase/common/components/ListEmptyState";
import { ListErrorState } from "metabase/common/components/ListErrorState";
import { useLocation, useNavigate } from "metabase/router";
import { Card, Flex, Stack } from "metabase/ui";
import * as Urls from "metabase/urls";
import type { WritebackActionId } from "metabase-types/api";

import { ActionSidebar } from "./ActionSidebar";
import { ActionTable } from "./ActionTable";
import S from "./MigrateModelActionsPage.module.css";
import { PageHeader } from "./PageHeader";
import { getModelActions, getParsedParams } from "./utils";

export function MigrateModelActionsPage() {
  const location = useLocation();
  const navigate = useNavigate();
  const { data: actions = [], isLoading, error } = useListActionsQuery({});
  const { ref: containerRef, width: containerWidth } = useElementSize();
  const [isResizing, { open: startResizing, close: stopResizing }] =
    useDisclosure();
  const { actionId } = getParsedParams(location);
  const modelActions = getModelActions(actions);
  const isSelectedActionListed = modelActions.some(
    (action) => action.id === actionId,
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
          ) : !isLoading && modelActions.length === 0 ? (
            <ListEmptyState label={t`No model actions yet`} />
          ) : (
            <ActionTable
              actions={modelActions}
              isLoading={isLoading}
              onSelect={(action) => handleSelect(action.id)}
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
