import { memo } from "react";

import { skipToken, useGetActionQuery, useGetCardQuery } from "metabase/api";
import { DelayedLoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper/DelayedLoadingAndErrorWrapper";
import { SidebarResizableBox } from "metabase/common/components/SidebarResizableBox";
import { Box, Center, Stack } from "metabase/ui";
import type { WritebackActionId } from "metabase-types/api";

import S from "./ActionSidebar.module.css";
import { InfoSection } from "./InfoSection";
import { LocationSection } from "./LocationSection";
import { MoveSection } from "./MoveSection";
import { SidebarHeader } from "./SidebarHeader";

type ActionSidebarProps = {
  actionId: WritebackActionId;
  containerWidth: number;
  onResizeStart: () => void;
  onResizeStop: () => void;
  onClose: () => void;
  onConvert: (actionId: WritebackActionId) => void;
};

export const ActionSidebar = memo(function ActionSidebar({
  actionId,
  containerWidth,
  onResizeStart,
  onResizeStop,
  onClose,
  onConvert,
}: ActionSidebarProps) {
  const {
    data: action,
    isLoading: isActionLoading,
    error: actionError,
  } = useGetActionQuery({ id: actionId });
  const {
    data: card,
    isLoading: isCardLoading,
    error: cardError,
  } = useGetCardQuery(
    action?.model_id != null ? { id: action.model_id } : skipToken,
  );

  const isLoading = isActionLoading || isCardLoading;
  const error = actionError ?? cardError;

  return (
    <SidebarResizableBox
      containerWidth={containerWidth}
      onResizeStart={onResizeStart}
      onResizeStop={onResizeStop}
    >
      <Box
        className={S.sidebar}
        p="xl"
        bg="background_page-primary"
        data-testid="model-action-sidebar"
      >
        {isLoading || error != null || action == null || card == null ? (
          <Center>
            <DelayedLoadingAndErrorWrapper loading={isLoading} error={error} />
          </Center>
        ) : (
          <Stack gap="xl">
            <SidebarHeader action={action} card={card} onClose={onClose} />
            <LocationSection card={card} />
            <MoveSection
              action={action}
              card={card}
              onMove={() => onConvert(action.id)}
            />
            <InfoSection action={action} />
          </Stack>
        )}
      </Box>
    </SidebarResizableBox>
  );
});
