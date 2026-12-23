import { useDisclosure } from "@mantine/hooks";
import type { MouseEvent, ReactNode } from "react";
import { t } from "ttag";

import { NewDashboardModal } from "metabase/common/CreateDashboard/NewDashboardModal";
import { ForwardRefLink } from "metabase/common/components/Link";
import { NewMenuItemAIExploration } from "metabase/metabot/components/NewMenuItemAIExploration";
import { useDispatch } from "metabase/redux";
import { closeNavbar } from "metabase/redux/app";
import { Box, Icon, Menu } from "metabase/ui";
import * as Urls from "metabase/urls";
import { hasModifierKeys } from "metabase/utils/keyboard";
import type { CollectionId, IconName } from "metabase-types/api";

import { trackNewMenuItemClicked } from "./analytics";
import { useNewItemMenuData } from "./hooks";

type NewItemMenuProps = {
  collectionId?: CollectionId;
  trigger?: ReactNode;
};

export function NewItemMenu({ collectionId, trigger }: NewItemMenuProps) {
  const [isDashboardOpen, { open: openDashboard, close: closeDashboard }] =
    useDisclosure();
  const {
    questionUrl,
    nativeQuestionUrl,
    canCreateQueries,
    canWriteToCollections,
    hasNlqAccess,
    hasDatabaseWithJsonEngine,
  } = useNewItemMenuData({ collectionId });

  if (!canCreateQueries && !nativeQuestionUrl && !canWriteToCollections) {
    return null;
  }

  return (
    <>
      <Menu position="bottom-end">
        <Menu.Target>
          <Box>{trigger}</Box>
        </Menu.Target>
        <Menu.Dropdown>
          {canCreateQueries && hasNlqAccess && <NewMenuItemAIExploration />}
          {questionUrl != null && (
            <QuestionMenuItem questionUrl={questionUrl} />
          )}
          {nativeQuestionUrl != null && (
            <NativeQuestionMenuItem
              nativeQuestionUrl={nativeQuestionUrl}
              hasDatabaseWithJsonEngine={hasDatabaseWithJsonEngine}
            />
          )}
          {canWriteToCollections && (
            <DashboardMenuItem onClick={openDashboard} />
          )}
          {canWriteToCollections && (
            <DocumentMenuItem collectionId={collectionId} />
          )}
        </Menu.Dropdown>
      </Menu>
      {isDashboardOpen && (
        <NewDashboardModal
          collectionId={collectionId}
          onClose={closeDashboard}
        />
      )}
    </>
  );
}

type QuestionMenuItemProps = {
  questionUrl: string;
};

function QuestionMenuItem({ questionUrl }: QuestionMenuItemProps) {
  return (
    <MenuLinkItem to={questionUrl} icon="insight">
      {t`Question`}
    </MenuLinkItem>
  );
}

type NativeQuestionMenuItemProps = {
  nativeQuestionUrl: string;
  hasDatabaseWithJsonEngine: boolean;
};

function NativeQuestionMenuItem({
  nativeQuestionUrl,
  hasDatabaseWithJsonEngine,
}: NativeQuestionMenuItemProps) {
  return (
    <MenuLinkItem to={nativeQuestionUrl} icon="sql">
      {hasDatabaseWithJsonEngine ? t`Native query` : t`SQL query`}
    </MenuLinkItem>
  );
}

type DashboardMenuItemProps = {
  onClick: () => void;
};

function DashboardMenuItem({ onClick }: DashboardMenuItemProps) {
  const handleClick = () => {
    trackNewMenuItemClicked("dashboard");
    onClick();
  };

  return (
    <Menu.Item leftSection={<Icon name="dashboard" />} onClick={handleClick}>
      {t`Dashboard`}
    </Menu.Item>
  );
}

type DocumentMenuItemProps = {
  collectionId: CollectionId | undefined;
};

function DocumentMenuItem({ collectionId }: DocumentMenuItemProps) {
  return (
    <MenuLinkItem to={Urls.newDocument({ collectionId })} icon="document">
      {t`Document`}
    </MenuLinkItem>
  );
}

type MenuLinkItemProps = {
  to: string;
  icon: IconName;
  children: ReactNode;
};

function MenuLinkItem({ to, icon, children }: MenuLinkItemProps) {
  const dispatch = useDispatch();

  const handleClick = (event: MouseEvent) => {
    if (!hasModifierKeys(event)) {
      dispatch(closeNavbar());
    }
  };

  return (
    <Menu.Item
      component={ForwardRefLink}
      to={to}
      leftSection={<Icon name={icon} />}
      onClick={handleClick}
    >
      {children}
    </Menu.Item>
  );
}
