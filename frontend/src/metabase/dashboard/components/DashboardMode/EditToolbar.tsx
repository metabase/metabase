import { t } from "ttag";

import { Box } from "metabase/ui";

import { DashboardHeaderButtonRow } from "../DashboardHeader/DashboardHeaderButtonRow/DashboardHeaderButtonRow";

import S from "./DashboardMode.module.css";

const doNothing = () => undefined;

/**
 * PROTOTYPE: the buttons that add things to a dashboard (a card, text, a link, a section, a
 * filter), moved from the header to a toolbar that floats at the bottom of the cards.
 */
export function EditToolbar() {
  return (
    <Box
      className={S.Toolbar}
      role="toolbar"
      aria-label={t`Add to dashboard`}
      data-testid="dashboard-edit-toolbar"
    >
      {/* resetting filters is a button of the dashboard when it isn't being edited */}
      <DashboardHeaderButtonRow
        canResetFilters={false}
        onResetFilters={doNothing}
      />
    </Box>
  );
}
