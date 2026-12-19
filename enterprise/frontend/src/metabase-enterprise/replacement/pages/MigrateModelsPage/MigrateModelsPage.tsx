import { useDisclosure, useElementSize } from "@mantine/hooks";
import cx from "classnames";
import { t } from "ttag";

import { useSearchQuery } from "metabase/api";
import { ListEmptyState } from "metabase/common/components/ListEmptyState";
import { ListErrorState } from "metabase/common/components/ListErrorState";
import { useLocation, useNavigate } from "metabase/router";
import { Card, Flex, Stack } from "metabase/ui";
import * as Urls from "metabase/urls";
import type { CardId } from "metabase-types/api";

import S from "./MigrateModelsPage.module.css";
import { ModelSidebar } from "./ModelSidebar";
import { ModelTable } from "./ModelTable";
import { PageHeader } from "./PageHeader";
import { getParsedParams } from "./utils";

export function MigrateModelsPage() {
  const location = useLocation();
  const navigate = useNavigate();
  const { data, isLoading, error } = useSearchQuery({
    models: ["dataset"],
    context: "model-migration",
  });
  const { ref: containerRef, width: containerWidth } = useElementSize();
  const [isResizing, { open: startResizing, close: stopResizing }] =
    useDisclosure();
  const { modelId } = getParsedParams(location);
  const searchResults = data?.data ?? [];
  const isSelectedModelListed = searchResults.some(
    (result) => result.id === modelId,
  );

  const handleSelect = (cardId: CardId | undefined) => {
    navigate(Urls.transformMigrateModels({ modelId: cardId }), {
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
            <ListEmptyState label={t`No models yet`} />
          ) : (
            <ModelTable
              searchResults={searchResults}
              isLoading={isLoading}
              onSelect={(result) => handleSelect(Number(result.id))}
            />
          )}
        </Card>
      </Stack>
      {modelId != null && isSelectedModelListed && (
        <ModelSidebar
          cardId={modelId}
          containerWidth={containerWidth}
          onResizeStart={startResizing}
          onResizeStop={stopResizing}
          onClose={() => handleSelect(undefined)}
        />
      )}
    </Flex>
  );
}
