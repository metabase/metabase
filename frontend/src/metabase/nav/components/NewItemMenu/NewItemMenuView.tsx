import type { MouseEvent, ReactNode } from "react";
import { useCallback, useMemo, useState } from "react";
import { t } from "ttag";

import { ForwardRefLink } from "metabase/common/components/Link";
import { getUserCanWriteToCollections } from "metabase/current-user";
import { NewMenuItemAIExploration } from "metabase/metabot/components/NewMenuItemAIExploration";
import { useUserMetabotPermissions } from "metabase/metabot/hooks";
import { useQuestionFromOptsBuilder } from "metabase/metadata-store";
import {
  AnalysisKindMenuItem,
  getAnalysisKinds,
} from "metabase/product-analytics-core";
import { useDispatch, useSelector } from "metabase/redux";
import { setOpenModal } from "metabase/redux/ui";
import { getSetting } from "metabase/settings";
import { Box, Icon, Menu } from "metabase/ui";
import * as Urls from "metabase/urls";
import { hasModifierKeys } from "metabase/utils/keyboard";
import type { CollectionId, ProductAnalyticsKind } from "metabase-types/api";

import { trackNewMenuItemClicked } from "./analytics";

const focusElement = (element: HTMLElement | null) => element?.focus();

export interface NewItemMenuProps {
  className?: string;
  collectionId?: CollectionId;
  trigger?: ReactNode;
  triggerIcon?: string;
  triggerTooltip?: string;
  hasDataAccess: boolean;
  hasNativeWrite: boolean;
  hasDatabaseWithJsonEngine: boolean;
  unsupportedAnalysisKinds: readonly ProductAnalyticsKind[];
  onCloseNavbar: () => void;
}

export const NewItemMenuView = ({
  collectionId,
  trigger,
  hasDataAccess,
  hasNativeWrite,
  hasDatabaseWithJsonEngine,
  unsupportedAnalysisKinds,
  onCloseNavbar,
}: NewItemMenuProps) => {
  const dispatch = useDispatch();
  // "Product analysis" swaps the menu's items for the kinds of analysis.
  const [isPickingAnalysisKind, setIsPickingAnalysisKind] = useState(false);
  const buildQuestion = useQuestionFromOptsBuilder();

  const lastUsedDatabaseId = useSelector((state) =>
    getSetting(state, "last-used-native-database-id"),
  );

  const canWriteToCollections = useSelector(getUserCanWriteToCollections);

  const { hasNlqAccess } = useUserMetabotPermissions();

  const handleLinkClick = useCallback(
    (event: MouseEvent) => {
      if (!hasModifierKeys(event)) {
        onCloseNavbar();
      }
    },
    [onCloseNavbar],
  );

  const menuItems = useMemo(() => {
    const items = [];

    if (hasDataAccess && hasNlqAccess) {
      items.push(<NewMenuItemAIExploration key="nlq" />);
    }

    if (hasDataAccess) {
      items.push(
        <Menu.Item
          key="question"
          component={ForwardRefLink}
          to={Urls.newQuestion(
            buildQuestion({ collectionId, cardType: "question" }),
            { mode: "notebook", creationType: "custom_question" },
          )}
          onClick={handleLinkClick}
          leftSection={<Icon name="insight" />}
        >
          {t`Question`}
        </Menu.Item>,
      );
    }

    if (hasNativeWrite) {
      items.push(
        <Menu.Item
          key="native"
          component={ForwardRefLink}
          to={Urls.newQuestion(
            buildQuestion({
              DEPRECATED_RAW_MBQL_type: "native",
              collectionId,
              cardType: "question",
              DEPRECATED_RAW_MBQL_databaseId: lastUsedDatabaseId || undefined,
            }),
            { creationType: "native_question" },
          )}
          onClick={handleLinkClick}
          leftSection={<Icon name="sql" />}
        >
          {hasDatabaseWithJsonEngine ? t`Native query` : t`SQL query`}
        </Menu.Item>,
      );
    }

    if (hasDataAccess) {
      items.push(
        <Menu.Item
          key="product-analysis"
          closeMenuOnClick={false}
          onClick={() => setIsPickingAnalysisKind(true)}
          leftSection={<Icon name="funnel" />}
        >
          {t`Product analysis`}
        </Menu.Item>,
      );
    }

    if (canWriteToCollections) {
      items.push(
        <Menu.Item
          key="dashboard"
          onClick={() => {
            trackNewMenuItemClicked("dashboard");
            dispatch(setOpenModal("dashboard"));
          }}
          leftSection={<Icon name="dashboard" />}
        >
          {t`Dashboard`}
        </Menu.Item>,
      );
    }

    items.push(
      <Menu.Item
        key="document"
        component={ForwardRefLink}
        to="/document/new"
        onClick={handleLinkClick}
        leftSection={<Icon name="document" />}
      >
        {t`Document`}
      </Menu.Item>,
    );

    return items;
  }, [
    hasDataAccess,
    hasNativeWrite,
    collectionId,
    lastUsedDatabaseId,
    hasDatabaseWithJsonEngine,
    dispatch,
    canWriteToCollections,
    hasNlqAccess,
    handleLinkClick,
    buildQuestion,
  ]);

  if (menuItems.length === 0) {
    return null;
  }

  return (
    <Menu position="bottom-end" onOpen={() => setIsPickingAnalysisKind(false)}>
      <Menu.Target>
        <Box>{trigger}</Box>
      </Menu.Target>
      <Menu.Dropdown>
        {isPickingAnalysisKind
          ? getAnalysisKinds().map((kindInfo, index) => (
              <AnalysisKindMenuItem
                key={kindInfo.kind}
                kindInfo={kindInfo}
                to={Urls.newProductAnalysis(kindInfo.kind)}
                unavailableReason={
                  unsupportedAnalysisKinds.includes(kindInfo.kind)
                    ? t`None of your databases support this kind of analysis.`
                    : undefined
                }
                // The swap unmounts the focused item, so focus moves to the
                // first kind instead of the page.
                itemRef={index === 0 ? focusElement : undefined}
                onClick={handleLinkClick}
              />
            ))
          : menuItems}
      </Menu.Dropdown>
    </Menu>
  );
};
