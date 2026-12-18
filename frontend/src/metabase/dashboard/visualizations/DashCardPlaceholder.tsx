import { t } from "ttag";

import { editBlankCardData } from "metabase/dashboard/components/CardQuerySidebar";
import { getSidebar } from "metabase/dashboard/selectors";
import { useDispatch, useSelector } from "metabase/redux";
import { Button, Flex, Icon, Text } from "metabase/ui";
import type { VisualizationProps } from "metabase/visualizations/types";
import type { VisualizationDefinition } from "metabase/viz-core";
import type { Dashboard, VirtualDashboardCard } from "metabase-types/api";

type Props = VisualizationProps & {
  dashcard: VirtualDashboardCard;
  dashboard: Dashboard;
  isEditingParameter?: boolean;
};

function DashCardPlaceholderInner({
  dashcard,
  isDashboard,
  isEditing,
  isEditingParameter,
}: Props) {
  const dispatch = useDispatch();
  // PROTOTYPE: in "Card builder", the card stays blank while the side panel
  // asks for its data, and it offers to pick its data there
  const sidebar = useSelector(getSidebar);
  const isPickingData =
    sidebar.name === "cardQuery" && sidebar.props.dashcardId === dashcard.id;

  if (!isDashboard) {
    return null;
  }

  const pointerEvents = isEditingParameter ? "none" : "all";

  // PROTOTYPE: a blank card has a title and one button, which opens the panel's default view
  // however the card was started
  return (
    <Flex
      p={2}
      pos="relative"
      style={{ flex: 1, pointerEvents }}
      opacity={isEditingParameter ? 0.25 : 1}
    >
      {isEditing && (
        <Text pos="absolute" top={11} left={15} fw="bold" lh={1.22}>
          {t`New question`}
        </Text>
      )}
      {isEditing && !isPickingData && (
        <Flex align="center" justify="center" w="100%">
          <Button
            variant="light"
            color="neutral"
            leftSection={<Icon name="add" />}
            onClick={() => dispatch(editBlankCardData(dashcard.id))}
            style={{ pointerEvents }}
            onMouseDown={preventDragging}
            onPointerDown={preventDragging}
          >{t`Add data`}</Button>
        </Flex>
      )}
    </Flex>
  );
}

DashCardPlaceholderInner.displayName = "DashCardPlaceholder";

/**
 * Prevents React portal event bubbling from triggering grid item drags.
 *
 * React portals (used by modals) bubble synthetic events through the React
 * component tree, not the DOM tree. This means clicks inside a modal rendered
 * by this component would bubble up to DraggableCore on the grid item and
 * initiate a drag. We stop both mousedown and pointerdown because Cypress
 * (and browsers) dispatch both events, and React processes them as separate
 * synthetic event dispatches — stopPropagation on one doesn't affect the other.
 */
function preventDragging(e: React.SyntheticEvent) {
  e.stopPropagation();
}

const PlaceholderViz: VisualizationDefinition = {
  getUiName: () => t`Empty card`,
  identifier: "placeholder",
  iconName: "table",

  canSavePng: false,
  noHeader: true,
  hidden: true,
  disableSettingsConfig: true,
  supportPreviewing: false,

  checkRenderable: () => {
    // always renderable
  },
};

export const DashCardPlaceholder = Object.assign(
  DashCardPlaceholderInner,
  PlaceholderViz,
);
