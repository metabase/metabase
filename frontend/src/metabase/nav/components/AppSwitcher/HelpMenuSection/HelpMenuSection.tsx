import { t } from "ttag";

import { ExternalLink } from "metabase/common/components/ExternalLink";
import { ForwardRefLink } from "metabase/common/components/Link";
import { useDispatch, useSelector } from "metabase/redux";
import { logout } from "metabase/redux/auth";
import {
  getCanAccessOnboardingPage,
  getIsNewInstance,
} from "metabase/selectors/onboarding";
import { getApplicationName } from "metabase/selectors/whitelabel";
import { Box, Divider, Menu } from "metabase/ui";
import * as Urls from "metabase/urls";

type HelpLink = {
  visible: boolean;
  href: string;
};

type HelpMenuSectionProps = {
  helpLink: HelpLink;
  onAboutClick: () => void;
  onShortcutsClick: () => void;
  onDiagnosticsClick: () => void;
};

export function HelpMenuSection({
  helpLink,
  onAboutClick,
  onShortcutsClick,
  onDiagnosticsClick,
}: HelpMenuSectionProps) {
  return (
    <>
      <Divider w="100%" my="sm" />
      <Box px="lg">
        <Menu.Sub position="left-start" offset={20} closeDelay={350}>
          <Menu.Sub.Target>
            <Menu.Sub.Item>{t`Help`}</Menu.Sub.Item>
          </Menu.Sub.Target>
          <Menu.Sub.Dropdown data-testid="help-submenu">
            {helpLink.visible && <HelpLinkMenuItem href={helpLink.href} />}
            <OnboardingMenuItem />
            <KeyboardShortcutsMenuItem onClick={onShortcutsClick} />
            <DiagnosticsMenuItem onClick={onDiagnosticsClick} />
            <AboutMenuItem onClick={onAboutClick} />
          </Menu.Sub.Dropdown>
        </Menu.Sub>
        <SignOutMenuItem />
      </Box>
    </>
  );
}

type HelpLinkMenuItemProps = {
  href: string;
};

function HelpLinkMenuItem({ href }: HelpLinkMenuItemProps) {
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

type KeyboardShortcutsMenuItemProps = {
  onClick: () => void;
};

function KeyboardShortcutsMenuItem({
  onClick,
}: KeyboardShortcutsMenuItemProps) {
  return <Menu.Item onClick={onClick}>{t`Keyboard shortcuts`}</Menu.Item>;
}

type DiagnosticsMenuItemProps = {
  onClick: () => void;
};

function DiagnosticsMenuItem({ onClick }: DiagnosticsMenuItemProps) {
  return <Menu.Item onClick={onClick}>{t`Download diagnostics`}</Menu.Item>;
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
