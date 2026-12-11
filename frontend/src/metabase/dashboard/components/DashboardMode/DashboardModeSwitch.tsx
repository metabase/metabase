import { t } from "ttag";

import { openAddQuestionSidebar } from "metabase/dashboard/actions/ui";
import { useDashboardContext } from "metabase/dashboard/context";
import { PrototypeIcon } from "metabase/prototype";
import { useDispatch } from "metabase/redux";
import { SegmentedControl } from "metabase/ui";

import { setDashboardMode, useDashboardMode } from "./dashboard-mode";

/**
 * PROTOTYPE: the Build / Style switch in the header of a dashboard that is being edited.
 * Figma: "Replace the visualizer", node 132:6158.
 */
export function DashboardModeSwitch() {
  const mode = useDashboardMode();
  const dispatch = useDispatch();
  const { sidebar } = useDashboardContext();
  return (
    <SegmentedControl
      aria-label={t`Editing mode`}
      value={mode}
      itemPaddingX="lg"
      data={[
        {
          value: "build",
          ariaLabel: t`Build`,
          icon: <PrototypeIcon name="pen" />,
          withTooltip: true,
        },
        {
          value: "style",
          ariaLabel: t`Style`,
          icon: <PrototypeIcon name="paintbrush" />,
          withTooltip: true,
        },
      ]}
      onChange={(nextMode) => {
        setDashboardMode(nextMode);
        // "Build" with no card selected shows what can be added, as after deselecting a card
        if (nextMode === "build" && sidebar.name == null) {
          dispatch(openAddQuestionSidebar());
        }
      }}
    />
  );
}
