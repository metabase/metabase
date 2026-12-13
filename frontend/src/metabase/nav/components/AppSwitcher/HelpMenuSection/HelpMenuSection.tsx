import { t } from "ttag";

import { trackErrorDiagnosticModalOpened } from "metabase/common/components/ErrorPages/analytics";
import { ExternalLink } from "metabase/common/components/ExternalLink";
import { ForwardRefLink } from "metabase/common/components/Link";
import { useHelpLink } from "metabase/common/hooks";
import { useDispatch, useSelector } from "metabase/redux";
import { openDiagnostics } from "metabase/redux/app";
import { logout } from "metabase/redux/auth";
import { setOpenModal } from "metabase/redux/ui";
import {
  getCanAccessOnboardingPage,
  getIsNewInstance,
} from "metabase/selectors/onboarding";
import { getApplicationName } from "metabase/selectors/whitelabel";
import { Box, Divider, Menu } from "metabase/ui";
import * as Urls from "metabase/urls";

type HelpMenuSectionProps = {
  onAboutClick: () => void;
};

export function HelpMenuSection({ onAboutClick }: HelpMenuSectionProps) {
  return (
    <>
      <Divider w="100%" my="sm" />
      <Box px="lg">
        <Menu.Sub position="left-start" offset={20} closeDelay={350}>
          <Menu.Sub.Target>
            <Menu.Sub.Item>{t`Help`}</Menu.Sub.Item>
          </Menu.Sub.Target>
          <Menu.Sub.Dropdown data-testid="help-submenu">
            <HelpLinkMenuItem />
            <OnboardingMenuItem />
            <KeyboardShortcutsMenuItem />
            <DiagnosticsMenuItem />
            <AboutMenuItem onClick={onAboutClick} />
          </Menu.Sub.Dropdown>
        </Menu.Sub>
        <SignOutMenuItem />
      </Box>
    </>
  );
}

function HelpLinkMenuItem() {
  const { href, visible } = useHelpLink();

  if (!visible) {
    return null;
  }

  return (
    <Menu.Item component={ExternalLink} href={href}>
      {t`Get help`}
    </Menu.Item>
  );
}

function OnboardingMenuItem() {
  const canAccessOnboardingPage = useSelector(getCanAccessOnboardingPage);
  const isNewInstance = useSelector(getIsNewInstance);
  const showOnboardingLink = !isNewInstance && canAccessOnboardingPage;

  if (!showOnboardingLink) {
    return null;
  }

  return (
    <Menu.Item component={ForwardRefLink} to={Urls.gettingStarted()}>
      {/* eslint-disable-next-line metabase/no-literal-metabase-strings -- This string only shows for non-whitelabeled instances */}
      {t`How to use Metabase`}
    </Menu.Item>
  );
}

function KeyboardShortcutsMenuItem() {
  const dispatch = useDispatch();
  const handleClick = () => dispatch(setOpenModal("help"));

  return <Menu.Item onClick={handleClick}>{t`Keyboard shortcuts`}</Menu.Item>;
}

function DiagnosticsMenuItem() {
  const dispatch = useDispatch();
  const handleClick = () => {
    trackErrorDiagnosticModalOpened("profile-menu");
    dispatch(openDiagnostics());
  };

  return <Menu.Item onClick={handleClick}>{t`Download diagnostics`}</Menu.Item>;
}

type AboutMenuItemProps = {
  onClick: () => void;
};

function AboutMenuItem({ onClick }: AboutMenuItemProps) {
  const applicationName = useSelector(getApplicationName);

  return <Menu.Item onClick={onClick}>{t`About ${applicationName}`}</Menu.Item>;
}

function SignOutMenuItem() {
  const dispatch = useDispatch();
  const handleClick = () => dispatch(logout());

  return <Menu.Item onClick={handleClick}>{t`Sign out`}</Menu.Item>;
}
