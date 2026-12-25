import { t } from "ttag";

import { PrototypeIcon } from "metabase/prototype";
import { SegmentedControl } from "metabase/ui";

import { setDashboardMode, useDashboardMode } from "./dashboard-mode";

/**
 * PROTOTYPE: the Build / Style switch in the header of a dashboard that is being edited. It
 * opens no side panel: going to "Build" leaves the side of the dashboard as it is.
 * Figma: "Replace the visualizer", node 132:6158.
 */
export function DashboardModeSwitch() {
  const mode = useDashboardMode();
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
      onChange={setDashboardMode}
    />
  );
}
