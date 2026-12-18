import cx from "classnames";
import type { ReactNode } from "react";
import { t } from "ttag";

import {
  LoadingSkeleton,
  getSkeletonLineWidth,
} from "metabase/common/components/Skeletons";
import {
  ActionIcon,
  Box,
  FixedSizeIcon,
  Flex,
  Group,
  Skeleton,
  Stack,
  Text,
  Tooltip,
} from "metabase/ui";
import { isMac } from "metabase/utils/browser";

import { AREA_LAYOUT_TOOLTIP_OPEN_DELAY } from "../../constants";

import S from "./AreaLayout.module.css";
import { useAreaLayoutShortcuts } from "./hooks";

type AreaLayoutProps = {
  logo: ReactNode;
  title?: ReactNode;
  testId: string;
  headerControls?: ReactNode;
  upperNav: ReactNode;
  lowerNav?: ReactNode;
  children?: ReactNode;
  isLoading: boolean;
  isNavbarOpened: boolean;
  onNavbarToggle: (isOpened: boolean) => void;
};

/**
 * Shared layout container for top-level "areas" (Data Studio, Monitor, …).
 */
export function AreaLayout({
  logo,
  title,
  testId,
  headerControls,
  upperNav,
  lowerNav,
  children,
  isLoading,
  isNavbarOpened,
  onNavbarToggle,
}: AreaLayoutProps) {
  useAreaLayoutShortcuts({ isNavbarOpened, onNavbarToggle });

  if (isLoading) {
    return <AreaLayoutSkeleton isNavbarOpened={isNavbarOpened} />;
  }

  return (
    <Flex h="100%">
      <Stack
        className={cx(S.nav, { [S.opened]: isNavbarOpened })}
        h="100%"
        p="0.75rem"
        justify="space-between"
        data-testid={testId}
      >
        <Stack gap="lg" flex={1} mih={0} className={S.upperGroup}>
          <AreaLayoutNavbarHeader
            logo={logo}
            title={title}
            headerControls={headerControls}
            isNavbarOpened={isNavbarOpened}
            onNavbarToggle={onNavbarToggle}
          />
          {upperNav}
        </Stack>
        {lowerNav && <Stack gap="0.75rem">{lowerNav}</Stack>}
      </Stack>
      <Box h="100%" flex={1} miw={0}>
        {children}
      </Box>
    </Flex>
  );
}

const NAV_TABS_SKELETON_COUNT = 6;

/** The area's navbar, while what it needs to lay itself out loads. */
function AreaLayoutSkeleton({ isNavbarOpened }: { isNavbarOpened: boolean }) {
  return (
    <Flex h="100%">
      <LoadingSkeleton
        className={cx(S.nav, { [S.opened]: isNavbarOpened })}
        h="100%"
        p="0.75rem"
        gap="lg"
      >
        <Flex align="center" gap="sm" mt="sm" mb="0.75rem">
          <Skeleton h="2rem" w="2rem" circle />
          {isNavbarOpened && <Skeleton h={14} w={100} radius="xs" />}
        </Flex>
        <Stack gap={0}>
          {Array.from({ length: NAV_TABS_SKELETON_COUNT }, (_, index) => (
            <Flex
              key={index}
              align="center"
              justify={isNavbarOpened ? "start" : "center"}
              gap="sm"
              p="sm"
            >
              <Skeleton h={16} w={16} radius="xs" flex="none" />
              {isNavbarOpened && (
                <Skeleton h={12} w={getSkeletonLineWidth(index)} radius="xs" />
              )}
            </Flex>
          ))}
        </Stack>
      </LoadingSkeleton>
      <Box h="100%" flex={1} miw={0} />
    </Flex>
  );
}

type AreaLayoutNavbarHeaderProps = {
  logo: ReactNode;
  title?: ReactNode;
  headerControls?: ReactNode;
  isNavbarOpened: boolean;
  onNavbarToggle: (isOpened: boolean) => void;
};

function AreaLayoutNavbarHeader({
  logo,
  title,
  headerControls,
  isNavbarOpened,
  onNavbarToggle,
}: AreaLayoutNavbarHeaderProps) {
  return (
    <Flex
      align="center"
      justify={isNavbarOpened ? "space-between" : "center"}
      mb="0.75rem"
      mt="sm"
    >
      <Group gap="sm">
        <Box
          className={cx(S.logoWrapper, { [S.navbarClosed]: !isNavbarOpened })}
        >
          <Box className={S.logo}>{logo}</Box>
          {!isNavbarOpened && (
            <AreaLayoutNavbarToggle
              isNavbarOpened={isNavbarOpened}
              onNavbarToggle={onNavbarToggle}
            />
          )}
        </Box>
        {isNavbarOpened && title && (
          <Text fw="bold" c="text-primary">
            {title}
          </Text>
        )}
        {isNavbarOpened && headerControls}
      </Group>
      {isNavbarOpened && (
        <AreaLayoutNavbarToggle
          isNavbarOpened
          onNavbarToggle={onNavbarToggle}
        />
      )}
    </Flex>
  );
}

type AreaLayoutNavbarToggleProps = {
  isNavbarOpened: boolean;
  onNavbarToggle: (isOpened: boolean) => void;
};

function AreaLayoutNavbarToggle({
  isNavbarOpened,
  onNavbarToggle,
}: AreaLayoutNavbarToggleProps) {
  const message = isNavbarOpened ? t`Close sidebar` : t`Open sidebar`;
  const modKey = isMac() ? "⌘" : "Ctrl";
  const label = `${message} ([ ${t`or`} ${modKey} + .)`;

  return (
    <Tooltip label={label} openDelay={AREA_LAYOUT_TOOLTIP_OPEN_DELAY}>
      <ActionIcon
        variant="subtle"
        aria-label={label}
        className={S.toggle}
        onClick={() => onNavbarToggle(!isNavbarOpened)}
      >
        <FixedSizeIcon
          name={isNavbarOpened ? "sidebar_closed" : "sidebar_open"}
          c="text-secondary"
        />
      </ActionIcon>
    </Tooltip>
  );
}
