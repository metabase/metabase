import { t } from "ttag";

import { FixedSizeIcon, Flex, Stack, Text, UnstyledButton } from "metabase/ui";

import { NAVBAR_TAB_PANEL_ID } from "../constants";
import type { NavbarTab, NavbarTabId } from "../types";
import { getNavbarTabElementId } from "../utils";

import S from "./NavbarTabList.module.css";

type NavbarTabListProps = {
  tabs: NavbarTab[];
  selectedTabId: NavbarTabId;
  onSelect: (tabId: NavbarTabId) => void;
};

export function NavbarTabList({
  tabs,
  selectedTabId,
  onSelect,
}: NavbarTabListProps) {
  return (
    <Stack
      role="tablist"
      aria-label={t`Navigation`}
      aria-orientation="vertical"
      gap={0}
    >
      {tabs.map((tab) => (
        <NavbarTabButton
          key={tab.id}
          tab={tab}
          isSelected={tab.id === selectedTabId}
          onSelect={onSelect}
        />
      ))}
    </Stack>
  );
}

type NavbarTabButtonProps = {
  tab: NavbarTab;
  isSelected: boolean;
  onSelect: (tabId: NavbarTabId) => void;
};

function NavbarTabButton({ tab, isSelected, onSelect }: NavbarTabButtonProps) {
  return (
    <UnstyledButton
      className={S.tab}
      role="tab"
      id={getNavbarTabElementId(tab.id)}
      aria-selected={isSelected}
      aria-controls={NAVBAR_TAB_PANEL_ID}
      bg={isSelected ? "core-brand" : undefined}
      c={isSelected ? "text-primary-inverse" : undefined}
      bdrs="xxs"
      pl="md"
      pr="sm"
      onClick={() => onSelect(tab.id)}
    >
      <Flex align="center">
        <Flex align="center" p="xxs">
          <FixedSizeIcon
            name={tab.icon}
            aria-hidden
            c={isSelected ? "text-primary-inverse" : "core-brand"}
          />
        </Flex>
        <Text c="inherit" fw="bold" py="sm" pl="xxs" truncate>
          {tab.label}
        </Text>
      </Flex>
    </UnstyledButton>
  );
}
