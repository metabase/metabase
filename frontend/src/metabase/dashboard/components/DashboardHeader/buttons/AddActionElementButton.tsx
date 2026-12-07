import { t } from "ttag";

import { ToolbarButton } from "metabase/common/components/ToolbarButton";
import { addActionToDashboard } from "metabase/dashboard/actions";
import { useDashboardContext } from "metabase/dashboard/context/context";
import { PrototypeIcon } from "metabase/prototype";
import { useDispatch } from "metabase/redux";

import { useIsCardBuilder } from "../../DashboardMode";

export const AddActionElementButton = () => {
  const { dashboard, selectedTabId } = useDashboardContext();
  const dispatch = useDispatch();
  const isCardBuilder = useIsCardBuilder();

  const onAddAction = () => {
    if (dashboard) {
      dispatch(
        addActionToDashboard({
          dashId: dashboard.id,
          tabId: selectedTabId,
          displayType: "button",
          action: {},
        }),
      );
    }
  };

  return (
    <ToolbarButton
      aria-label={t`Add action`}
      onClick={onAddAction}
      icon="click"
      tooltipLabel={t`Add action button`}
    >
      {/* PROTOTYPE: "Card builder" tries its own icons */}
      {isCardBuilder ? <PrototypeIcon name="button" /> : undefined}
    </ToolbarButton>
  );
};
