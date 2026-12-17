import { t } from "ttag";

import { setDashboardAttributes } from "metabase/dashboard/actions";
import { trackDashboardWidthChange } from "metabase/dashboard/analytics";
import {
  getDashboardComplete,
  getHasModelActionsEnabled,
} from "metabase/dashboard/selectors";
import {
  PROTOTYPE_VERSION,
  isVersionCOrLater,
  usePrototypeSetting,
} from "metabase/prototype";
import { useDispatch, useSelector } from "metabase/redux";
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
import { useDashboardMode } from "./dashboard-mode";

/**
 * PROTOTYPE: what the header of a dashboard that is being edited has on its right. In "Build",
 * the buttons that add things (a card, text, a link, a section, a filter, an action button). In
 * "Style", the dashboard's own style choices. Then the Build / Style switch.
 * Figma: "Replace the visualizer", nodes 132:5755 and 132:6009; node 209:236 for Version C.
 */
export function EditToolbar() {
  const mode = useDashboardMode();
  const [version] = usePrototypeSetting(PROTOTYPE_VERSION);
  return (
    <Flex
      align="center"
      gap={mode === "build" && !isVersionCOrLater(version) ? "lg" : "xl"}
      data-testid="dashboard-edit-toolbar"
    >
      {mode === "build" ? <AddButtons /> : <FullWidthSwitch />}
      <DashboardModeSwitch />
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
  const dispatch = useDispatch();
  const dashboard = useSelector(getDashboardComplete);
  if (!dashboard) {
    return null;
  }
  const handleChange = (isFullWidth: boolean) => {
    const width = isFullWidth ? "full" : "fixed";
    dispatch(
      setDashboardAttributes({ id: dashboard.id, attributes: { width } }),
    );
    trackDashboardWidthChange(dashboard.id, width);
  };
  return (
    <Switch
      checked={dashboard.width === "full"}
      label={t`Full width`}
      onChange={(event) => handleChange(event.currentTarget.checked)}
    />
  );
}
