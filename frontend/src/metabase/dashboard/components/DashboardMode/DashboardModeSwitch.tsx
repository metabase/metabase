import { useEffect } from "react";
import { t } from "ttag";

import { SegmentedControl } from "metabase/ui";

import S from "./DashboardMode.module.css";
import {
  type DashboardMode,
  setDashboardMode,
  useDashboardMode,
} from "./dashboard-mode";

const getModeOptions = (): { value: DashboardMode; label: string }[] => [
  { value: "build", label: t`Build` },
  { value: "style", label: t`Style` },
  { value: "preview", label: t`Preview` },
];

/**
 * PROTOTYPE: the switch in the header of a dashboard that is being edited. Escape leaves the
 * preview.
 */
export function DashboardModeSwitch({
  isInToolbar = false,
}: {
  /** In the floating toolbar, as in the "Notebook" variant */
  isInToolbar?: boolean;
}) {
  const mode = useDashboardMode();

  useEffect(() => {
    if (mode !== "preview") {
      return;
    }
    const handleKeyDown = (event: KeyboardEvent) => {
      if (event.key === "Escape") {
        setDashboardMode("build");
      }
    };
    window.addEventListener("keydown", handleKeyDown);
    return () => window.removeEventListener("keydown", handleKeyDown);
  }, [mode]);

  return (
    <SegmentedControl
      className={isInToolbar ? S.ToolbarModeSwitch : S.ModeSwitch}
      aria-label={t`Editing mode`}
      value={mode}
      data={getModeOptions()}
      onChange={setDashboardMode}
    />
  );
}
