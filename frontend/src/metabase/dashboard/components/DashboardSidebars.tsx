import { useEffect } from "react";

import { SIDEBAR_NAME } from "metabase/dashboard/constants";
import { useDashboardContext } from "metabase/dashboard/context";
import { getEditingParameterInlineDashcard } from "metabase/dashboard/selectors";
import { PROTOTYPE_VERSION, usePrototypeSetting } from "metabase/prototype";
import { useSelector } from "metabase/redux";
import { isQuestionDashCard } from "metabase/utils/dashboard";

import { ActionSidebar } from "./ActionSidebar";
import { AddCardSidebar } from "./AddCardSidebar";
import { CardQuerySidebar } from "./CardQuerySidebar";
import { ClickBehaviorSidebar } from "./ClickBehaviorSidebar/ClickBehaviorSidebar";
import { DashboardEventsSidebar } from "./DashboardEventsSidebar";
import { DashboardInfoSidebar } from "./DashboardInfoSidebar";
import { useDashboardMode } from "./DashboardMode";
import { DashboardSettingsSidebar } from "./DashboardSettingsSidebar";
import DashboardSubscriptionsSidebar from "./DashboardSubscriptionsSidebar";
import { ParameterSidebar } from "./ParameterSidebar";

export function DashboardSidebars() {
  const { isFullscreen, isEditing, sidebar, closeSidebar } =
    useDashboardContext();

  // PROTOTYPE: "Style" has nothing to add, so the "Add" panel is never there: it closes when the
  // dashboard goes to "Style"
  const isStyling = useDashboardMode() === "style" && isEditing;
  const isHiddenAddPanel =
    isStyling && sidebar.name === SIDEBAR_NAME.addQuestion;
  useEffect(() => {
    if (isHiddenAddPanel) {
      closeSidebar();
    }
  }, [isHiddenAddPanel, closeSidebar]);

  // PROTOTYPE ("Filters tab"): the settings of a card's filter are a page of the card's panel
  const [version] = usePrototypeSetting(PROTOTYPE_VERSION);
  const filterDashcard = useSelector(getEditingParameterInlineDashcard);
  const isCardFilterInCardPanel =
    version === "d" &&
    filterDashcard != null &&
    isQuestionDashCard(filterDashcard);

  if (isFullscreen || isHiddenAddPanel) {
    return null;
  }

  switch (sidebar.name) {
    case SIDEBAR_NAME.addQuestion:
      return <AddCardSidebar />;
    case SIDEBAR_NAME.action: {
      return <ActionSidebar />;
    }
    case SIDEBAR_NAME.clickBehavior:
      return <ClickBehaviorSidebar />;

    case SIDEBAR_NAME.editParameter:
      // the same element as for `cardQuery`, so the panel keeps its state between the two
      return isCardFilterInCardPanel ? (
        <CardQuerySidebar />
      ) : (
        <ParameterSidebar />
      );
    case SIDEBAR_NAME.settings:
      return <DashboardSettingsSidebar />;
    case SIDEBAR_NAME.sharing:
      return <DashboardSubscriptionsSidebar />;
    case SIDEBAR_NAME.info:
      return <DashboardInfoSidebar />;
    case SIDEBAR_NAME.events:
      return <DashboardEventsSidebar />;
    case SIDEBAR_NAME.cardQuery:
      return <CardQuerySidebar />;
    default:
      return null;
  }
}
