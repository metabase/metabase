import { useMemo, useState } from "react";
import { t } from "ttag";

import { ForwardRefLink } from "metabase/common/components/Link";
import { CopyLinkButton } from "metabase/embedding/components/SharingMenu/ActionButtons/CopyLinkButton";
import { useQuestionFromOptsBuilder } from "metabase/metadata-store";
import { AggregationPicker } from "metabase/querying/common/components/AggregationPicker";
import { FilterPicker } from "metabase/querying/filters/components/FilterPicker/FilterPicker";
import { useNavigate } from "metabase/router";
import { ActionIcon, Button, Icon, Menu, Popover, Tooltip } from "metabase/ui";
import * as Urls from "metabase/urls";
import * as Lib from "metabase-lib";

import { usePublishedTableLocation } from "../../hooks/use-published-table-location";

interface TableActionsProps {
  /** The table with the filters added on this page. New filters go on it. */
  filterQuery: Lib.Query;
  /** What the page shows, less the search text. A question starts from it. */
  questionQuery: Lib.Query;
  onFilterQueryChange: (query: Lib.Query) => void;
  onRefresh: () => void;
  /** Offers to save the page's filters as a segment. Left out, no offer. */
  onSaveSegment?: () => void;
}

/**
 * The buttons at the top right of the page. A filter stays on the page; a
 * summary leaves it for a question, because its result is no longer a list of
 * the table's rows.
 */
export function TableActions({
  filterQuery,
  questionQuery,
  onFilterQueryChange,
  onRefresh,
  onSaveSegment,
}: TableActionsProps) {
  const navigate = useNavigate();
  const buildQuestion = useQuestionFromOptsBuilder();
  const { basePath } = usePublishedTableLocation();
  const [isFilterOpen, setIsFilterOpen] = useState(false);
  const [isSummarizeOpen, setIsSummarizeOpen] = useState(false);

  const operators = useMemo(
    () => Lib.availableAggregationOperators(questionQuery, -1),
    [questionQuery],
  );

  const editorUrl = useMemo(
    () =>
      Urls.newQuestion(
        buildQuestion({ dataset_query: Lib.toJsQuery(questionQuery) }),
        { mode: "notebook" },
      ),
    [questionQuery, buildQuestion],
  );

  const handleSummarize = (query: Lib.Query) => {
    const question = buildQuestion({
      dataset_query: Lib.toJsQuery(query),
    }).setDefaultDisplay();
    navigate(Urls.newQuestion(question));
  };

  return (
    <>
      {onSaveSegment && (
        <Button
          variant="light"
          size="md"
          onClick={onSaveSegment}
          data-testid="save-segment-button"
        >
          {t`Save`}
        </Button>
      )}
      <Popover
        opened={isFilterOpen}
        onChange={setIsFilterOpen}
        position="bottom-end"
      >
        <Popover.Target>
          <Button
            size="md"
            leftSection={<Icon name="filter" />}
            onClick={() => setIsFilterOpen((isOpen) => !isOpen)}
          >
            {t`Filter`}
          </Button>
        </Popover.Target>
        <Popover.Dropdown>
          <FilterPicker
            query={filterQuery}
            stageIndex={-1}
            // Segments are picked in the header's breadcrumbs.
            withSegments={false}
            onSelect={(filter) =>
              onFilterQueryChange(Lib.filter(filterQuery, -1, filter))
            }
            onClose={() => setIsFilterOpen(false)}
          />
        </Popover.Dropdown>
      </Popover>

      <Popover
        opened={isSummarizeOpen}
        onChange={setIsSummarizeOpen}
        position="bottom-end"
      >
        <Popover.Target>
          <Button
            size="md"
            leftSection={<Icon name="sum" />}
            onClick={() => setIsSummarizeOpen((isOpen) => !isOpen)}
          >
            {t`Summarize`}
          </Button>
        </Popover.Target>
        <Popover.Dropdown>
          <AggregationPicker
            query={questionQuery}
            stageIndex={-1}
            operators={operators}
            onQueryChange={handleSummarize}
            onClose={() => setIsSummarizeOpen(false)}
          />
        </Popover.Dropdown>
      </Popover>

      <Tooltip label={t`Open in the editor`}>
        <ActionIcon
          component={ForwardRefLink}
          to={editorUrl}
          size="md"
          aria-label={t`Open in the editor`}
          data-testid="editor-link"
        >
          <Icon name="notebook" />
        </ActionIcon>
      </Tooltip>

      <Tooltip label={t`Refresh`}>
        <ActionIcon size="md" aria-label={t`Refresh`} onClick={onRefresh}>
          <Icon name="refresh" />
        </ActionIcon>
      </Tooltip>

      {/* PROTOTYPE: a table has no public link or embed, which the Share menu
          of a saved question offers, so this one only copies the page's link. */}
      <Menu position="bottom-end">
        <Menu.Target>
          <Tooltip label={t`Share`}>
            <ActionIcon
              size="md"
              aria-label={t`Share`}
              data-testid="sharing-menu-button"
            >
              <Icon name="share" />
            </ActionIcon>
          </Tooltip>
        </Menu.Target>
        <Menu.Dropdown p="sm" data-testid="sharing-menu">
          <CopyLinkButton url={`${window.location.origin}${basePath}`} />
        </Menu.Dropdown>
      </Menu>
    </>
  );
}
