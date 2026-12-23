import { useMemo, useState } from "react";
import { t } from "ttag";
import _ from "underscore";

import { NotFound } from "metabase/common/components/ErrorPages";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import {
  getCanPush,
  getIsSyncUiVisible,
} from "metabase/common/remote-sync/selectors";
import { usePageTitle } from "metabase/hooks/use-page-title";
import { useSelector } from "metabase/redux";
import { getCanGoBack, useNavigate } from "metabase/router";
import {
  Box,
  Flex,
  Group,
  Icon,
  SegmentedControl,
  Stack,
  Text,
  TextInput,
  Title,
} from "metabase/ui";
import {
  useGetExportPreflightQuery,
  useGetRemoteSyncChangesQuery,
} from "metabase-enterprise/api";
import type {
  RemoteSyncDirtyItem,
  RemoteSyncDirtyItemKey,
} from "metabase-types/api";

import type { SyncTask } from "../../components/AppBarControls/types";
import { SyncTaskModal } from "../../components/SyncTaskModal";

import { ChangeDetails } from "./ChangeDetails";
import { ChangesFilter } from "./ChangesFilter";
import {
  ChangesTree,
  filterChanges,
  findChangeNode,
  getLocationTree,
  getPersonTree,
} from "./ChangesTree";
import { EditorColorsContext, useEditorColors } from "./EditorAvatars";
import S from "./PushChangesPage.module.css";
import { PushChangesSkeleton } from "./PushChangesSkeleton";
import { PushForm } from "./PushForm";
import { TreePane } from "./TreePane";
import { type ChangeType, getChangeType, useCardTypes } from "./change-type";
import type { ChangesGrouping } from "./types";

export function PushChangesPage() {
  const isVisible = useSelector(getIsSyncUiVisible);
  const canPush = useSelector(getCanPush);

  usePageTitle(t`Review and push changes`);

  if (!isVisible || !canPush) {
    return <NotFound />;
  }

  return <PushChanges />;
}

function PushChanges() {
  const navigate = useNavigate();
  const [task, setTask] = useState<SyncTask | null>(null);
  const [openedAt] = useState(() => Date.now());
  const changes = useGetRemoteSyncChangesQuery(undefined, {
    refetchOnMountOrArgChange: true,
  });
  const preflight = useGetExportPreflightQuery(undefined, {
    refetchOnMountOrArgChange: true,
  });
  const isFetching = changes.isFetching || preflight.isFetching;
  const error = changes.error ?? preflight.error;
  // Cached results can be from before the last push, so wait for the ones requested by this page. Later refetches, such
  // as after a revert, keep the page and the typed commit message in place.
  const isLoaded =
    (changes.fulfilledTimeStamp ?? 0) >= openedAt &&
    (preflight.fulfilledTimeStamp ?? 0) >= openedAt;

  const handleLeave = () => {
    if (getCanGoBack()) {
      navigate(-1);
    } else {
      navigate("/");
    }
  };

  const handleTaskFailed = () => {
    setTask(null);
    changes.refetch();
    preflight.refetch();
  };

  return (
    <Flex direction="column" h="100%" data-testid="push-changes-page">
      <Title order={3} px="lg" py="md">{t`Review and push changes`}</Title>
      {error != null ? (
        <LoadingAndErrorWrapper loading={false} error={error} />
      ) : !isLoaded || changes.data == null || preflight.data == null ? (
        <PushChangesSkeleton />
      ) : (
        <>
          <ReviewChanges items={changes.data.dirty} />
          <Box px="lg" py="md" className={S.footer}>
            <PushForm
              // The strategy that is selected at first depends on these
              key={`${preflight.data.has_changes}-${preflight.data.clean}`}
              items={changes.data.dirty}
              preflight={preflight.data}
              isDisabled={isFetching}
              onTaskStarted={setTask}
              onCancel={handleLeave}
            />
          </Box>
        </>
      )}
      {task != null && (
        <SyncTaskModal
          title={task.title}
          taskId={task.id}
          onClose={handleTaskFailed}
          onSuccess={handleLeave}
        />
      )}
    </Flex>
  );
}

type ReviewChangesProps = {
  items: RemoteSyncDirtyItem[];
};

function ReviewChanges({ items }: ReviewChangesProps) {
  const [selectedGrouping, setSelectedGrouping] =
    useState<ChangesGrouping>("location");
  const [selectedKey, setSelectedKey] = useState<RemoteSyncDirtyItemKey | null>(
    null,
  );
  const editorCount = _.uniq(
    items.flatMap((item) => item.changed_by.map((editor) => editor.id)),
  ).length;
  const hasSeveralEditors = editorCount > 1;
  const grouping = hasSeveralEditors ? selectedGrouping : "location";
  const [searchText, setSearchText] = useState("");
  const query = searchText.trim();
  const editorColors = useEditorColors(items);
  const cardTypes = useCardTypes(items);
  const [checkedTypes, setCheckedTypes] = useState<ChangeType[]>([]);
  const availableTypes = useMemo(
    () => _.uniq(items.map((item) => getChangeType(item, cardTypes))),
    [items, cardTypes],
  );
  // A checked type can go away when its last change is reverted
  const selectedTypes = useMemo(
    () => availableTypes.filter((type) => checkedTypes.includes(type)),
    [availableTypes, checkedTypes],
  );
  const isFiltered = query !== "" || selectedTypes.length > 0;
  const getTree = grouping === "person" ? getPersonTree : getLocationTree;
  const nodes = useMemo(() => getTree(items), [getTree, items]);
  const visibleNodes = useMemo(
    () =>
      isFiltered
        ? getTree(
            filterChanges(items, { query, types: selectedTypes, cardTypes }),
          )
        : nodes,
    [getTree, isFiltered, items, query, selectedTypes, cardTypes, nodes],
  );
  // Filtering only narrows the tree, so the selected change stays open even when it doesn't match
  const selectedItem =
    items.find((item) => item.key === selectedKey) ??
    findChangeNode(nodes)?.data?.change;

  return (
    <EditorColorsContext.Provider value={editorColors}>
      <Box className={S.review}>
        <TreePane>
          <Stack gap="md" p="md">
            {hasSeveralEditors && (
              <SegmentedControl
                fullWidth
                value={grouping}
                onChange={(value) =>
                  setSelectedGrouping(
                    value === "person" ? "person" : "location",
                  )
                }
                data={[
                  { value: "location", label: t`By location` },
                  { value: "person", label: t`By person` },
                ]}
              />
            )}
            <Group gap="sm" wrap="nowrap">
              <TextInput
                flex={1}
                miw={0}
                aria-label={t`Search changes`}
                placeholder={t`Search...`}
                leftSection={<Icon name="search" />}
                value={searchText}
                onChange={(event) => setSearchText(event.target.value)}
              />
              <ChangesFilter
                availableTypes={availableTypes}
                selectedTypes={selectedTypes}
                onChange={setCheckedTypes}
              />
            </Group>
          </Stack>
          <Box className={S.treeScroll} px="md" pb="md">
            {isFiltered && visibleNodes.length === 0 ? (
              <Text c="text-secondary" ta="center" py="md">
                {selectedTypes.length > 0
                  ? t`No changes match your search and filters.`
                  : t`No changes match your search.`}
              </Text>
            ) : (
              <ChangesTree
                // A new search or filter expands every folder, so that no match is hidden in a collapsed one
                key={`${grouping}-${selectedTypes.join()}-${query}`}
                nodes={visibleNodes}
                selectedKey={selectedItem?.key}
                onSelect={setSelectedKey}
              />
            )}
          </Box>
        </TreePane>
        <Box className={S.detailsPane} p="lg" pt="md">
          {selectedItem ? (
            <ChangeDetails
              key={selectedItem.key}
              item={selectedItem}
              type={
                selectedItem.model === "card"
                  ? cardTypes.get(selectedItem.key)
                  : selectedItem.model
              }
            />
          ) : (
            <Group justify="center" py="xl">
              <Text c="text-secondary">{t`There are no changes to push.`}</Text>
            </Group>
          )}
        </Box>
      </Box>
    </EditorColorsContext.Provider>
  );
}
