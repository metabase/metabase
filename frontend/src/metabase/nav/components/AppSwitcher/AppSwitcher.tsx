import { useDidUpdate, useDisclosure } from "@mantine/hooks";

import { ErrorDiagnosticModalWrapper } from "metabase/common/components/ErrorPages";
import { trackErrorDiagnosticModalOpened } from "metabase/common/components/ErrorPages/analytics";
import { useHelpLink } from "metabase/common/hooks";
import { PaletteShortcutsModal } from "metabase/palette/components/PaletteShortcutsModal";
import { useLocation } from "metabase/router";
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
  const [isAboutOpen, { open: openAbout, close: closeAbout }] = useDisclosure();
  const [isShortcutsOpen, { open: openShortcuts, close: closeShortcuts }] =
    useDisclosure();
  const [
    isDiagnosticsOpen,
    { open: openDiagnostics, close: closeDiagnostics },
  ] = useDisclosure();
  const { pathname } = useLocation();

  const helpLink = useHelpLink();

  useDidUpdate(closeShortcuts, [pathname]);

  const handleDiagnosticsOpen = () => {
    trackErrorDiagnosticModalOpened("profile-menu");
    openDiagnostics();
  };

  return (
    <>
      <Menu position="bottom-end" shadow="sm" width={200} offset={9}>
        <AppSwitcherTarget className={className} />
        <Menu.Dropdown w={320} px="0">
          <ProfileMenuItem />
          <AppLinksSection />
          <HelpMenuSection
            helpLink={helpLink}
            onAboutClick={openAbout}
            onShortcutsClick={openShortcuts}
            onDiagnosticsClick={handleDiagnosticsOpen}
          />
        </Menu.Dropdown>
      </Menu>
      <AboutModal opened={isAboutOpen} onClose={closeAbout} />
      {isShortcutsOpen && (
        <PaletteShortcutsModal open onClose={closeShortcuts} />
      )}
      {isDiagnosticsOpen && (
        <ErrorDiagnosticModalWrapper isModalOpen onClose={closeDiagnostics} />
      )}
    </>
  );
}
