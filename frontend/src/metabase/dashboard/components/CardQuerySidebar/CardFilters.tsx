import { type ComponentProps, useState } from "react";
import { t } from "ttag";

import type { Sidebar } from "metabase/common/components/Sidebar";
import { getParameterIconName } from "metabase/parameters/utils/ui";
import { useDispatch, useSelector } from "metabase/redux";
import {
  ActionIcon,
  Box,
  Button,
  Flex,
  Icon,
  ScrollArea,
  Text,
  Tooltip,
  UnstyledButton,
} from "metabase/ui";
import type { QuestionDashboardCard } from "metabase-types/api";

import {
  addParameter,
  removeParameter,
  setEditingParameter,
} from "../../actions";
import { useDashboardContext } from "../../context";
import { getParameters } from "../../selectors";
import { AddFilterParameterMenu } from "../AddFilterParameterMenu";
import { ParameterSidebar } from "../ParameterSidebar";

import DataS from "./CardDataEditor.module.css";
import S from "./CardFilters.module.css";
import PanelS from "./CardQuerySidebar.module.css";
import { editCardQuery } from "./actions";

const SMALL_ICON_SIZE = 12;

/**
 * PROTOTYPE ("Filters tab"): the "Filters" tab of the card panel. A pill per filter of the card,
 * with its settings and "x" shown while it's pointed at, and "Add filter" with the filter types.
 * The filters are the card's own dashboard filters, as "Add a filter" in the card's menu adds.
 * Figma: "Replace the visualizer", nodes 203:25399 (empty), 203:25580 and 203:26333 (pills).
 */
export function CardFiltersTab({
  dashcard,
}: {
  dashcard: QuestionDashboardCard;
}) {
  const dispatch = useDispatch();
  const [isMenuOpen, setIsMenuOpen] = useState(false);
  const parameters = useSelector(getParameters);
  const filterIds = dashcard.inline_parameters ?? [];
  const filters = parameters.filter((parameter) =>
    filterIds.includes(parameter.id),
  );

  return (
    <Box className={S.Tab} data-testid="card-filters-tab">
      {filters.length > 0 && (
        <Box className={DataS.Well}>
          {filters.map((filter) => (
            <Box
              key={filter.id}
              className={DataS.Pill}
              data-testid="card-filter-pill"
            >
              <Icon
                className={S.FilterIcon}
                name={getParameterIconName(filter)}
                size={SMALL_ICON_SIZE}
              />
              <Text className={DataS.PillLabel}>{filter.name}</Text>
              <Tooltip label={t`Settings`}>
                <UnstyledButton
                  className={DataS.PillButton}
                  aria-label={t`Settings of the filter ${filter.name}`}
                  onClick={() => dispatch(setEditingParameter(filter.id))}
                >
                  <Icon name="sliders" size={SMALL_ICON_SIZE} />
                </UnstyledButton>
              </Tooltip>
              <Tooltip label={t`Remove`}>
                <UnstyledButton
                  className={DataS.RemoveButton}
                  aria-label={t`Remove the filter ${filter.name}`}
                  onClick={async () => {
                    await dispatch(removeParameter(filter.id));
                    // removing a filter closes the sidebar: the card's panel opens again
                    dispatch(editCardQuery(dashcard.id, { isOnFilters: true }));
                  }}
                >
                  <Icon name="close" size={SMALL_ICON_SIZE} />
                </UnstyledButton>
              </Tooltip>
            </Box>
          ))}
        </Box>
      )}
      <AddFilterParameterMenu
        opened={isMenuOpen}
        position="bottom-end"
        onChange={setIsMenuOpen}
        // the new filter's settings open, as a page of this panel
        onAdd={(options) =>
          dispatch(addParameter({ options, dashcardId: dashcard.id }))
        }
      >
        <UnstyledButton
          className={DataS.AddButton}
          data-active={isMenuOpen || undefined}
          onClick={() => setIsMenuOpen((isOpen) => !isOpen)}
        >{t`Add filter`}</UnstyledButton>
      </AddFilterParameterMenu>
    </Box>
  );
}

/**
 * PROTOTYPE ("Filters tab"): the settings of one of the card's filters, as a page of the card
 * panel. The settings are the ones of the dashboard's filter sidebar, unchanged; the card shows
 * its column picker meanwhile, as it does with that sidebar.
 * Figma: "Replace the visualizer", node 203:26000.
 */
export function CardFilterSettings({ onClose }: { onClose: () => void }) {
  return <ParameterSidebar Shell={FilterSettingsShell} onClose={onClose} />;
}

/**
 * The page around the settings: a top bar with a back arrow and "Save", which both go back to
 * the "Filters" tab, and "Remove" in a bar at the bottom, which the settings scroll under.
 */
function FilterSettingsShell({
  children,
  onClose,
  onRemove,
  isCloseDisabled,
  closeTooltip,
  isRemoveDisabled,
  removeTooltip,
}: ComponentProps<typeof Sidebar>) {
  const { sidebar } = useDashboardContext();
  const isNew = "isNew" in sidebar.props && sidebar.props.isNew === true;
  return (
    <>
      <Flex className={PanelS.Header}>
        <Flex align="center" gap="xs">
          <Tooltip label={closeTooltip} disabled={!closeTooltip}>
            <ActionIcon
              className={PanelS.HeaderButton}
              variant="subtle"
              aria-label={t`Back`}
              disabled={isCloseDisabled}
              onClick={onClose}
            >
              <Icon name="arrow_left" />
            </ActionIcon>
          </Tooltip>
          <Text className={PanelS.Title}>
            {isNew ? t`Add filter` : t`Edit filter`}
          </Text>
        </Flex>
        <Tooltip label={closeTooltip} disabled={!closeTooltip}>
          <Button
            variant="subtle"
            size="compact-md"
            disabled={isCloseDisabled}
            onClick={onClose}
          >{t`Save`}</Button>
        </Tooltip>
      </Flex>
      <ScrollArea
        className={PanelS.TabPanel}
        data-testid="card-filter-settings"
      >
        <Box className={S.Settings}>{children}</Box>
      </ScrollArea>
      <Box className={PanelS.Footer}>
        <Tooltip label={removeTooltip} disabled={!removeTooltip}>
          <Button
            fullWidth
            variant="light"
            color="negative"
            disabled={isRemoveDisabled}
            onClick={onRemove}
          >{t`Remove`}</Button>
        </Tooltip>
      </Box>
    </>
  );
}
