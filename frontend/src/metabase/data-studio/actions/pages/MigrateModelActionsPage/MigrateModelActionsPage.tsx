import { useDisclosure, useElementSize } from "@mantine/hooks";
import cx from "classnames";
import { useState } from "react";
import { t } from "ttag";

import { useSearchQuery } from "metabase/api";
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
  const [convertedActionIds, setConvertedActionIds] = useState<
    WritebackActionId[]
  >([]);
  const { actionId } = getParsedParams(location);
  const searchResults = getModelActionResults(
    data?.data ?? [],
    convertedActionIds,
  );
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
          onConvert={(id) => {
            setConvertedActionIds((ids) => [...ids, id]);
            handleSelect(undefined);
          }}
        />
      )}
    </Flex>
  );
}
