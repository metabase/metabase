import { t } from "ttag";

import {
  getDashboardComplete,
  getHasModelActionsEnabled,
} from "metabase/dashboard/selectors";
import {
  PROTOTYPE_VERSION,
  isVersionCOrLater,
  usePrototypeSetting,
} from "metabase/prototype";
import { useSelector } from "metabase/redux";
import { Flex, Switch } from "metabase/ui";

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
import { useFullWidth } from "./use-full-width";

/**
 * PROTOTYPE: what the header of a dashboard that is being edited has on its right. In "Build",
 * the buttons that add things (a card, text, a link, a section, a filter, an action button). In
 * "Style", the dashboard's own style choices. Then the Build / Style switch.
 * In Version D, the style choices are in the settings menu at the right end, in both modes.
 * Figma: "Replace the visualizer", nodes 132:5755 and 132:6009; node 209:236 for Version C;
 * node 257:2537 for Version D.
 */
export function EditToolbar() {
  const mode = useDashboardMode();
  const [version] = usePrototypeSetting(PROTOTYPE_VERSION);
  const hasSettingsMenu = version === "vd";
  return (
    <Flex
      align="center"
      gap={mode === "build" && !isVersionCOrLater(version) ? "lg" : "xl"}
      data-testid="dashboard-edit-toolbar"
    >
      {mode === "build" && <AddButtons />}
      {mode === "style" && !hasSettingsMenu && <FullWidthSwitch />}
      <DashboardModeSwitch />
      {hasSettingsMenu && <DashboardSettingsMenu />}
    </Flex>
  );
}

function AddButtons() {
  const dashboard = useSelector(getDashboardComplete);
  const hasModelActionsEnabled = useSelector(getHasModelActionsEnabled);
  const canEdit = Boolean(dashboard?.can_write && !dashboard?.archived);
  const [version] = usePrototypeSetting(PROTOTYPE_VERSION);
  // PROTOTYPE: Version C always has the action button, also when no database has actions enabled
  const hasActionButton =
    canEdit && (isVersionCOrLater(version) || hasModelActionsEnabled);
  return (
    <Flex
      className={isVersionCOrLater(version) ? S.PlainAddButtons : S.AddButtons}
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

function FullWidthSwitch() {
  const [isFullWidth, setIsFullWidth] = useFullWidth();
  return (
    <Switch
      checked={isFullWidth}
      label={t`Full width`}
      onChange={(event) => setIsFullWidth(event.currentTarget.checked)}
    />
  );
}
