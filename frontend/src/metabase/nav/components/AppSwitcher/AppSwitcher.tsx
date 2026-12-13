import { useDisclosure } from "@mantine/hooks";

import { Menu } from "metabase/ui";

import { AboutModal } from "../AboutModal/AboutModal";

import { AppLinksSection } from "./AppLinksSection";
import { AppSwitcherTarget } from "./AppSwitcherTarget";
import { HelpMenuSection } from "./HelpMenuSection";
import { ProfileMenuItem } from "./ProfileMenuItem";

type AppSwitcherProps = {
  className?: string;
};

export function AppSwitcher({ className }: AppSwitcherProps) {
  const [isAboutOpen, { open: handleAboutOpen, close: handleAboutClose }] =
    useDisclosure();

  return (
    <>
      <Menu position="bottom-end" shadow="sm" width={200} offset={9}>
        <AppSwitcherTarget className={className} />
        <Menu.Dropdown w={320} px="0">
          <ProfileMenuItem />
          <AppLinksSection />
          <HelpMenuSection onAboutClick={handleAboutOpen} />
        </Menu.Dropdown>
      </Menu>
      <AboutModal opened={isAboutOpen} onClose={handleAboutClose} />
    </>
  );
}
