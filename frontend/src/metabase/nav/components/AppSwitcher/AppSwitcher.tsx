import { useDidUpdate, useDisclosure } from "@mantine/hooks";

import { ErrorDiagnosticModalWrapper } from "metabase/common/components/ErrorPages";
import { trackErrorDiagnosticModalOpened } from "metabase/common/components/ErrorPages/analytics";
import { ForwardRefLink } from "metabase/common/components/Link";
import { useHelpLink } from "metabase/common/hooks";
import { getUser } from "metabase/current-user";
import { PaletteShortcutsModal } from "metabase/palette/components/PaletteShortcutsModal";
import {
  PROTOTYPE_SETTINGS,
  PrototypeSettingsMenuItem,
} from "metabase/prototype";
import { useSelector } from "metabase/redux";
import { useLocation } from "metabase/router";
import { Avatar, Box, Divider, Group, Menu, Stack, Text } from "metabase/ui";
import * as Urls from "metabase/urls";

import { AboutModal } from "./AboutModal";
import { AppLinksSection } from "./AppLinksSection";
import { AppSwitcherTarget } from "./AppSwitcherTarget";
import { HelpMenuSection } from "./HelpMenuSection";
import { getUserInitials } from "./utils";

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
          <Divider w="100%" my="sm" />
          <Box px="lg">
            <PrototypeSettingsMenuItem settings={PROTOTYPE_SETTINGS} />
          </Box>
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

function ProfileMenuItem() {
  const user = useSelector(getUser);

  return (
    <Box px="lg">
      <Menu.Item
        component={ForwardRefLink}
        to={Urls.accountSettings()}
        data-testid="mode-switcher-profile-link"
      >
        <Group wrap="nowrap">
          <Avatar color="core-brand" radius="lg" size={32}>
            {getUserInitials(user)}
          </Avatar>
          <Stack gap="xxs">
            <Text lh="xs">{user?.first_name}</Text>
            <Text c="text-secondary" fz="md" lh="xs">
              {user?.email}
            </Text>
          </Stack>
        </Group>
      </Menu.Item>
    </Box>
  );
}
