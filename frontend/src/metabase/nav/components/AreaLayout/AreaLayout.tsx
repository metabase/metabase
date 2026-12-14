import cx from "classnames";
import type { ReactNode } from "react";
import { t } from "ttag";

import {
  ActionIcon,
  Box,
  Center,
  FixedSizeIcon,
  Flex,
  Group,
  Loader,
  Stack,
  Text,
  Tooltip,
} from "metabase/ui";
import { isMac } from "metabase/utils/browser";

import S from "../../area-layout.module.css";
import { AREA_LAYOUT_TOOLTIP_OPEN_DELAY } from "../../constants";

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
    return (
      <Center h="100%">
        <Loader />
      </Center>
    );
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
