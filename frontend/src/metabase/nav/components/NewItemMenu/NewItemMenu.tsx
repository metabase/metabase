import type { ReactNode } from "react";
import { t } from "ttag";

import { NewMenuItemAIExploration } from "metabase/metabot/components/NewMenuItemAIExploration";
import { useDispatch } from "metabase/redux";
import { setOpenModal } from "metabase/redux/ui";
import { Box, Icon, Menu } from "metabase/ui";
import * as Urls from "metabase/urls";
import type { CollectionId } from "metabase-types/api";

import { MenuLinkItem } from "./MenuLinkItem";
import { trackNewMenuItemClicked } from "./analytics";
import { useNewItemMenuData } from "./hooks";

type NewItemMenuProps = {
  collectionId?: CollectionId;
  trigger?: ReactNode;
};

export function NewItemMenu({ collectionId, trigger }: NewItemMenuProps) {
  const {
    questionUrl,
    nativeQuestionUrl,
    canCreateQueries,
    canWriteToCollections,
    hasNlqAccess,
    hasDatabaseWithJsonEngine,
  } = useNewItemMenuData(collectionId);

  return (
    <Menu position="bottom-end">
      <Menu.Target>
        <Box>{trigger}</Box>
      </Menu.Target>
      <Menu.Dropdown>
        {canCreateQueries && hasNlqAccess && <NewMenuItemAIExploration />}
        {questionUrl != null && <QuestionMenuItem questionUrl={questionUrl} />}
        {nativeQuestionUrl != null && (
          <NativeQuestionMenuItem
            nativeQuestionUrl={nativeQuestionUrl}
            hasDatabaseWithJsonEngine={hasDatabaseWithJsonEngine}
          />
        )}
        {canWriteToCollections && <DashboardMenuItem />}
        {canWriteToCollections && <DocumentMenuItem />}
      </Menu.Dropdown>
    </Menu>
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

function DashboardMenuItem() {
  const dispatch = useDispatch();

  const handleClick = () => {
    trackNewMenuItemClicked("dashboard");
    dispatch(setOpenModal("dashboard"));
  };

  return (
    <Menu.Item leftSection={<Icon name="dashboard" />} onClick={handleClick}>
      {t`Dashboard`}
    </Menu.Item>
  );
}

function DocumentMenuItem() {
  return (
    <MenuLinkItem to={Urls.newDocument()} icon="document">
      {t`Document`}
    </MenuLinkItem>
  );
}
