import { t } from "ttag";

import { Box, Divider } from "metabase/ui";

import { DashboardHeaderButtonRow } from "../DashboardHeader/DashboardHeaderButtonRow/DashboardHeaderButtonRow";

import S from "./DashboardMode.module.css";
import { DashboardModeSwitch } from "./DashboardModeSwitch";
import { useDashboardMode } from "./dashboard-mode";
import { useIsNotebookCardBuilder } from "./use-is-card-builder";

const doNothing = () => undefined;

/**
 * PROTOTYPE: the buttons that add things to a dashboard (a card, text, a link, a section, a
 * filter), moved from the header to a toolbar that floats at the bottom of the cards.
 */
export function EditToolbar() {
  const mode = useDashboardMode();
  // The "Notebook" variant has the Build / Style / Preview switch here, in
  // every mode, and not in the header
  const hasModeSwitch = useIsNotebookCardBuilder();
  if (!hasModeSwitch && mode !== "build") {
    return null;
  }
  return (
    <Box
      className={S.Toolbar}
      role="toolbar"
      aria-label={t`Add to dashboard`}
      data-testid="dashboard-edit-toolbar"
    >
      {hasModeSwitch && <DashboardModeSwitch isInToolbar />}
      {hasModeSwitch && mode === "build" && (
        <Divider orientation="vertical" className={S.ToolbarDivider} />
      )}
      {mode === "build" && (
        // resetting filters is a button of the dashboard when it isn't being edited
        <DashboardHeaderButtonRow
          canResetFilters={false}
          onResetFilters={doNothing}
        />
      )}
    </Box>
  );
}
