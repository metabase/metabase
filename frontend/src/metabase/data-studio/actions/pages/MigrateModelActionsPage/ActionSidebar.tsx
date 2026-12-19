import cx from "classnames";
import { type ReactNode, memo, useState } from "react";
import { t } from "ttag";

import { skipToken, useGetActionQuery, useGetCardQuery } from "metabase/api";
import { DateTime } from "metabase/common/components/DateTime";
import { ForwardRefLink, Link } from "metabase/common/components/Link";
import { DelayedLoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper/DelayedLoadingAndErrorWrapper";
import { SidebarResizableBox } from "metabase/common/components/SidebarResizableBox";
import CS from "metabase/css/core/index.css";
import {
  ActionIcon,
  Anchor,
  Box,
  Button,
  Center,
  FixedSizeIcon,
  Group,
  Icon,
  Card as MantineCard,
  Stack,
  Tooltip,
} from "metabase/ui";
import * as Urls from "metabase/urls";
import type {
  Card,
  IconName,
  WritebackAction,
  WritebackActionId,
} from "metabase-types/api";

import S from "./ActionSidebar.module.css";
import { MoveToDataActionsModal } from "./MoveToDataActionsModal";

type ActionSidebarProps = {
  actionId: WritebackActionId;
  containerWidth: number;
  onResizeStart: () => void;
  onResizeStop: () => void;
  onClose: () => void;
};

export const ActionSidebar = memo(function ActionSidebar({
  actionId,
  containerWidth,
  onResizeStart,
  onResizeStop,
  onClose,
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
            <MoveSection action={action} card={card} onMove={onClose} />
            <InfoSection action={action} />
          </Stack>
        )}
      </Box>
    </SidebarResizableBox>
  );
});

type SidebarHeaderProps = {
  action: WritebackAction;
  card: Card;
  onClose: () => void;
};

function SidebarHeader({ action, card, onClose }: SidebarHeaderProps) {
  const link = Urls.action({ id: card.id, name: card.name }, action.id);

  return (
    <Group gap="0.75rem" wrap="nowrap" align="start" justify="space-between">
      <Anchor
        className={cx(CS.textWrap, S.link)}
        component={ForwardRefLink}
        fz="h3"
        fw="bold"
        lh="h3"
        to={link}
        target="_blank"
      >
        {action.name}
      </Anchor>
      <Group gap="xxs" wrap="nowrap">
        <Tooltip label={t`Open in new tab`} openDelay={300}>
          <ActionIcon
            variant="subtle"
            component={ForwardRefLink}
            to={link}
            target="_blank"
            aria-label={t`Open in new tab`}
          >
            <FixedSizeIcon name="external" />
          </ActionIcon>
        </Tooltip>
        <ActionIcon variant="subtle" aria-label={t`Close`} onClick={onClose}>
          <FixedSizeIcon name="close" />
        </ActionIcon>
      </Group>
    </Group>
  );
}

type LocationSectionProps = {
  card: Card;
};

function LocationSection({ card }: LocationSectionProps) {
  return (
    <Stack role="region" aria-label={t`Location`} gap="sm">
      {card.collection != null && (
        <LocationLink
          label={card.collection.name}
          icon="folder"
          to={Urls.collection(card.collection)}
        />
      )}
      <LocationLink
        label={card.name}
        icon="model"
        to={Urls.card({ id: card.id, name: card.name })}
      />
    </Stack>
  );
}

type LocationLinkProps = {
  label: string;
  icon: IconName;
  to: string;
};

function LocationLink({ icon, label, to }: LocationLinkProps) {
  return (
    <Anchor component={Link} lh="1rem" to={to} target="_blank">
      <Group gap="sm" wrap="nowrap">
        <FixedSizeIcon name={icon} />
        {label}
      </Group>
    </Anchor>
  );
}

type MoveSectionProps = {
  action: WritebackAction;
  card: Card;
  onMove: () => void;
};

function MoveSection({ action, card, onMove }: MoveSectionProps) {
  const [opened, setOpened] = useState(false);

  return (
    <>
      <Box>
        <Button
          variant="filled"
          leftSection={<Icon name="bolt" />}
          onClick={() => setOpened(true)}
        >
          {t`Move to data actions`}
        </Button>
      </Box>
      <MoveToDataActionsModal
        action={action}
        card={card}
        opened={opened}
        onClose={() => setOpened(false)}
        onMove={onMove}
      />
    </>
  );
}

type InfoSectionProps = {
  action: WritebackAction;
};

function InfoSection({ action }: InfoSectionProps) {
  return (
    <MantineCard
      p={0}
      shadow="none"
      withBorder
      role="region"
      aria-label={t`Info`}
    >
      <InfoSectionItem label={t`Description`}>
        {action.description ? (
          <Box className={CS.textWrap}>{action.description}</Box>
        ) : (
          <Box c="text-secondary">{t`No description`}</Box>
        )}
      </InfoSectionItem>
      {action.creator != null && (
        <InfoSectionItem label={t`Created by`} date={action.created_at}>
          <Box className={CS.textWrap}>{action.creator.common_name}</Box>
        </InfoSectionItem>
      )}
    </MantineCard>
  );
}

type InfoSectionItemProps = {
  label: string;
  date?: string;
  children?: ReactNode;
};

function InfoSectionItem({ label, date, children }: InfoSectionItemProps) {
  return (
    <Stack className={S.section} p="lg" gap="xxs">
      <Box className={CS.textWrap} c="text-secondary" fz="sm" lh="h5">
        {label}
      </Box>
      <Group lh="h4" justify="space-between" wrap="nowrap">
        {children}
        {date != null && (
          <Box c="text-secondary">
            <DateTime className={CS.textNoWrap} value={date} unit="day" />
          </Box>
        )}
      </Group>
    </Stack>
  );
}
