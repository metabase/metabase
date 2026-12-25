import { t } from "ttag";

import { getDashboardComplete } from "metabase/dashboard/selectors";
import { useSelector } from "metabase/redux";
import { Flex } from "metabase/ui";

import {
  AddActionElementButton,
  AddFilterParameterButton,
  AddHeadingOrTextButton,
  AddQuestionButton,
  AddSectionButton,
} from "../DashboardHeader/buttons";
import { AddLinkOrEmbedButton } from "../DashboardHeader/buttons/AddLinkOrEmbedButton";

import S from "./DashboardMode.module.css";
import { DashboardModeSwitch } from "./DashboardModeSwitch";
import { DashboardSettingsMenu } from "./DashboardSettingsMenu";
import { useDashboardMode } from "./dashboard-mode";

/**
 * PROTOTYPE: what the header of a dashboard that is being edited has on its right. In "Build",
 * the buttons that add things (a card, text, a link, a section, a filter, an action button). In
 * "Style", nothing. Then the Build / Style switch, and the settings menu with the dashboard's own
 * style choices at the right end, in both modes.
 * Figma: "Replace the visualizer", node 257:2537.
 */
export function EditToolbar() {
  const mode = useDashboardMode();
  return (
    <Flex align="center" gap="xl" data-testid="dashboard-edit-toolbar">
      {mode === "build" && <AddButtons />}
      <DashboardModeSwitch />
      <DashboardSettingsMenu />
    </Flex>
  );
}

function AddButtons() {
  const dashboard = useSelector(getDashboardComplete);
  const canEdit = Boolean(dashboard?.can_write && !dashboard?.archived);
  // PROTOTYPE: the action button is always there, also when no database has actions enabled
  const hasActionButton = canEdit;
  return (
    <Flex
      className={S.PlainAddButtons}
      role="toolbar"
      aria-label={t`Add to dashboard`}
    >
      <AddQuestionButton />
      <AddHeadingOrTextButton />
      <AddLinkOrEmbedButton />
      <AddSectionButton />
      <AddFilterParameterButton />
      {hasActionButton && <AddActionElementButton />}
    </Flex>
  );
}
