import type { ReactNode } from "react";
import { t } from "ttag";

import { moveDashCardToTab } from "metabase/dashboard/actions";
import { getSelectedTabId, getTabs } from "metabase/dashboard/selectors";
import { supportsInlineParameters } from "metabase/dashboard/utils";
import type { NewParameterOpts } from "metabase/parameters/utils/dashboards";
import { useDispatch, useSelector } from "metabase/redux";
import { Icon, Menu, UnstyledButton } from "metabase/ui";
import * as Urls from "metabase/urls";
import {
  isQuestionDashCard,
  isVirtualDashCard,
} from "metabase/utils/dashboard";
import { getVisualizationRaw } from "metabase/viz-core";
import type Question from "metabase-lib/v1/Question";
import type {
  DashCardId,
  DashCardSeries,
  DashboardCard,
} from "metabase-types/api";

import {
  getDashboardParameterSections,
  getDefaultOptionForParameterSectionMap,
} from "../../../utils/dashboard-options";
import {
  editCardQuery,
  isInNotebookMode,
  switchToNotebookMode,
} from "../../CardQuerySidebar/actions";
import type { CardDraft } from "../../CardQuerySidebar/card-draft";
import { isNativeDatasetQuery } from "../../CardQuerySidebar/summarized-query";
import { getSavedAggregationId } from "../../CardQuerySidebar/summary/utils";
import { useCardDraft } from "../../CardQuerySidebar/use-card-draft";
import { canEditQuestion } from "../DashCardMenu/utils";

import S from "./DashCardActionsPanel.module.css";

type GoToLink = { label: string; url: string };

/**
 * Where the one saved thing on the card lives: its metric, measure or question. `null` for a
 * card that mixes several, and for one with nothing saved, like a count of a table's rows.
 */
export function getGoToLink(draft: CardDraft): GoToLink | null {
  const [series] = draft.series;
  if (series == null || draft.series.length > 1) {
    return null;
  }
  if (series.kind === "linked") {
    return { label: t`Go to question`, url: Urls.card(series.card) };
  }
  const { base, value } = series;
  if (value?.type === "metric") {
    const metricId = getSavedAggregationId(base, value.metric);
    return metricId == null
      ? null
      : { label: t`Go to metric home page`, url: Urls.metricAbout(metricId) };
  }
  if (value?.type === "measure") {
    const measureId = getSavedAggregationId(base, value.measure);
    return measureId == null
      ? null
      : { label: t`Go to measure`, url: Urls.exploreMeasure(measureId) };
  }
  return null;
}

interface Props {
  series: DashCardSeries;
  dashcard: DashboardCard;
  question: Question | null;
  onAddClickBehavior: () => void;
  onAddParameter: (options: NewParameterOpts) => void;
}

/**
 * PROTOTYPE: the "…" menu of the card's toolbar, with the actions that have no button of their own.
 * Figma: "Replace the visualizer", node 156:24942.
 */
export function BuilderToolbarMoreMenu({
  series,
  dashcard,
  question,
  onAddClickBehavior,
  onAddParameter,
}: Props) {
  const dispatch = useDispatch();
  const draft = useCardDraft(dashcard);
  const goToLink = getGoToLink(draft);

  // the same rules as the buttons of the panel this toolbar replaces
  const canAddClickBehavior =
    !isVirtualDashCard(dashcard) &&
    getVisualizationRaw(series)?.disableClickBehavior !== true;
  const canAddFilter =
    supportsInlineParameters(dashcard) &&
    isQuestionDashCard(dashcard) &&
    question != null &&
    canEditQuestion(question);
  // the same rules as "Edit in Notebook" in the card's panel
  const canEditInNotebook =
    isQuestionDashCard(dashcard) &&
    !isInNotebookMode(dashcard) &&
    !isNativeDatasetQuery(dashcard.card.dataset_query);
  const otherTabs = useOtherTabs();
  const hasActions =
    canEditInNotebook ||
    canAddClickBehavior ||
    canAddFilter ||
    otherTabs.length > 0;

  const handleEditInNotebook = () => {
    dispatch(switchToNotebookMode(dashcard.id));
    dispatch(editCardQuery(dashcard.id));
  };

  if (!hasActions && goToLink == null) {
    return null;
  }

  return (
    <Menu position="bottom-end">
      <Menu.Target>
        <UnstyledButton
          className={S.BuilderToolbarButton}
          aria-label={t`More actions`}
        >
          <Icon name="ellipsis" className={S.BuilderToolbarAppIcon} />
        </UnstyledButton>
      </Menu.Target>
      <Menu.Dropdown miw="13rem">
        {canEditInNotebook && (
          <Menu.Item
            leftSection={<Icon name="notebook" />}
            onClick={handleEditInNotebook}
          >{t`Edit in Notebook`}</Menu.Item>
        )}
        {canAddClickBehavior && (
          <Menu.Item
            leftSection={<Icon name="click" />}
            onClick={onAddClickBehavior}
          >{t`Add click behavior`}</Menu.Item>
        )}
        {canAddFilter && <AddFilterSubMenu onAdd={onAddParameter} />}
        <MoveToTabSubMenu dashcardId={dashcard.id} />
        {hasActions && goToLink != null && <Menu.Divider />}
        {goToLink != null && (
          <Menu.Item
            component="a"
            href={goToLink.url}
            target="_blank"
            rel="noreferrer"
            leftSection={<Icon name="external" />}
          >
            {goToLink.label}
          </Menu.Item>
        )}
      </Menu.Dropdown>
    </Menu>
  );
}

function useOtherTabs() {
  const tabs = useSelector(getTabs);
  const selectedTabId = useSelector(getSelectedTabId);
  return tabs.filter((tab) => tab.id !== selectedTabId);
}

/** "Move to tab", with the other tabs of the dashboard. Nothing when there is one tab. */
export function MoveToTabSubMenu({ dashcardId }: { dashcardId: DashCardId }) {
  const dispatch = useDispatch();
  const otherTabs = useOtherTabs();
  if (otherTabs.length === 0) {
    return null;
  }
  return (
    <Menu.Sub>
      <Menu.Sub.Target>
        <Menu.Sub.Item
          leftSection={<Icon name="move_card" />}
        >{t`Move to tab`}</Menu.Sub.Item>
      </Menu.Sub.Target>
      <Menu.Sub.Dropdown>
        {otherTabs.map((tab) => (
          <Menu.Item
            key={tab.id}
            maw={300}
            onClick={() =>
              dispatch(
                moveDashCardToTab({
                  dashCardId: dashcardId,
                  destinationTabId: tab.id,
                }),
              )
            }
          >
            {tab.name}
          </Menu.Item>
        ))}
      </Menu.Sub.Dropdown>
    </Menu.Sub>
  );
}

/** "Add a filter", which opens the kinds of filter to pick from. */
export function AddFilterSubMenu({
  onAdd,
  icon = <Icon name="filter" />,
}: {
  onAdd: (options: NewParameterOpts) => void;
  icon?: ReactNode;
}) {
  const defaultOptions = getDefaultOptionForParameterSectionMap();
  return (
    <Menu.Sub>
      <Menu.Sub.Target>
        <Menu.Sub.Item leftSection={icon}>{t`Add a filter`}</Menu.Sub.Item>
      </Menu.Sub.Target>
      <Menu.Sub.Dropdown>
        {getDashboardParameterSections().map((section) => {
          const option = defaultOptions[section.id];
          return (
            option != null && (
              <Menu.Item
                key={section.id}
                onClick={() =>
                  onAdd({
                    name: option.combinedName || option.name,
                    type: option.type,
                    sectionId: option.sectionId,
                  })
                }
              >
                {section.name}
              </Menu.Item>
            )
          );
        })}
      </Menu.Sub.Dropdown>
    </Menu.Sub>
  );
}
