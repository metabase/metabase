import { useMemo, useState } from "react";
import { t } from "ttag";

import { getErrorMessage } from "metabase/api/utils";
import { ConfirmModal } from "metabase/common/components/ConfirmModal";
import { DelayedLoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper/DelayedLoadingAndErrorWrapper";
import { UserAvatar } from "metabase/common/components/UserAvatar";
import { Link } from "metabase/router";
import {
  Anchor,
  Badge,
  Box,
  Button,
  Group,
  Icon,
  SegmentedControl,
  Stack,
  Tabs,
  Text,
} from "metabase/ui";
import { getRelativeTime } from "metabase/utils/time-dayjs";
import {
  useGetRemoteSyncChangeDiffQuery,
  useRevertRemoteSyncChangeMutation,
} from "metabase-enterprise/api";
import type {
  RemoteSyncChangeDiff,
  RemoteSyncDirtyItem,
  RemoteSyncFileDiff,
} from "metabase-types/api";

import { getItemUrl, getModelIcon } from "../../../../utils";
import { SummaryLine } from "../SummaryLine";
import { getEditorName, getStatusLabel } from "../utils";

import S from "./ChangeDetails.module.css";
import { YamlDiff } from "./YamlDiff";
import type { YamlDiffLayout } from "./types";
import {
  type LineCounts,
  getEditorNames,
  getLineCounts,
  getRevertMessage,
} from "./utils";

type ChangeDetailsTab = "summary" | "yaml";

type ChangeDetailsProps = {
  item: RemoteSyncDirtyItem;
};

/**
 * What changed in a synced item since the last push: what the change does, who made it and when, and the diff of
 * its YAML, with a way to revert it.
 */
export function ChangeDetails({ item }: ChangeDetailsProps) {
  const [tab, setTab] = useState<ChangeDetailsTab>("summary");
  const [layout, setLayout] = useState<YamlDiffLayout>("split");
  const {
    data: diff,
    error,
    isFetching,
  } = useGetRemoteSyncChangeDiffQuery({ key: item.key });
  const lineCounts = useMemo(
    () => diff && getLineCounts(diff.before, diff.after),
    [diff],
  );

  return (
    <Stack gap="md" h="100%" mih={0}>
      <DetailsHeader item={item} />
      <Tabs
        value={tab}
        onChange={(value) => setTab(value === "yaml" ? "yaml" : "summary")}
      >
        <Tabs.List>
          <Tabs.Tab value="summary">{t`Summary`}</Tabs.Tab>
          <Tabs.Tab
            value="yaml"
            rightSection={
              lineCounts && <LineCountsLabel lineCounts={lineCounts} />
            }
          >
            {t`YAML`}
          </Tabs.Tab>
        </Tabs.List>
      </Tabs>
      {tab === "summary" ? (
        <ChangeSummary item={item} diff={diff} />
      ) : isFetching || error != null || diff == null ? (
        <DelayedLoadingAndErrorWrapper loading={isFetching} error={error} />
      ) : (
        <Stack gap="sm" flex={1} mih={0}>
          <Group justify="space-between" wrap="nowrap">
            <Text fz="sm" c="text-secondary" truncate>
              {diff.path ?? t`New file`}
            </Text>
            <SegmentedControl
              value={layout}
              onChange={(value) =>
                setLayout(value === "unified" ? "unified" : "split")
              }
              data={[
                { value: "split", label: t`Side by side` },
                { value: "unified", label: t`Inline` },
              ]}
            />
          </Group>
          <Box flex={1} mih={0}>
            <YamlDiff
              before={diff.before ?? ""}
              after={diff.after ?? ""}
              layout={layout}
            />
          </Box>
        </Stack>
      )}
    </Stack>
  );
}

type DetailsHeaderProps = {
  item: RemoteSyncDirtyItem;
};

function DetailsHeader({ item }: DetailsHeaderProps) {
  const url = getItemUrl(item);

  return (
    <Group gap="sm" wrap="nowrap">
      <Icon name={getModelIcon(item.model)} c="text-secondary" />
      <Text fw="bold" fz="lg" truncate>
        {item.name}
      </Text>
      <Badge variant="light" className={S[item.sync_status]}>
        {getStatusLabel(item.sync_status)}
      </Badge>
      <Group gap="md" ml="auto" wrap="nowrap" className={S.actions}>
        {url != null && (
          <Anchor component={Link} to={url} target="_blank" fz="sm">
            <Group gap={4} wrap="nowrap">
              {t`Open`}
              <Icon name="external" size={12} />
            </Group>
          </Anchor>
        )}
        <RevertButton item={item} />
      </Group>
    </Group>
  );
}

type RevertButtonProps = {
  item: RemoteSyncDirtyItem;
};

function RevertButton({ item }: RevertButtonProps) {
  const [isConfirming, setIsConfirming] = useState(false);
  const [errorMessage, setErrorMessage] = useState<string>();
  const [revertChange] = useRevertRemoteSyncChangeMutation();

  const handleClose = () => {
    setIsConfirming(false);
    setErrorMessage(undefined);
  };

  const handleRevert = async () => {
    try {
      await revertChange({ key: item.key }).unwrap();
      handleClose();
    } catch (error) {
      setErrorMessage(getErrorMessage(error, t`Couldn't revert this change`));
    }
  };

  return (
    <>
      <Button
        size="compact-sm"
        variant="default"
        leftSection={<Icon name="revert" size={12} />}
        onClick={() => setIsConfirming(true)}
      >
        {t`Revert`}
      </Button>
      <ConfirmModal
        opened={isConfirming}
        title={t`Revert ${item.name}?`}
        content={
          item.changed_by.length > 0
            ? t`This discards the changes by ${getEditorNames(item.changed_by)}.`
            : null
        }
        message={getRevertMessage(item)}
        confirmButtonText={
          item.sync_status === "create" ? t`Revert and delete` : t`Revert`
        }
        errorMessage={errorMessage}
        onConfirm={handleRevert}
        onClose={handleClose}
      />
    </>
  );
}

type ChangeSummaryProps = {
  item: RemoteSyncDirtyItem;
  diff: RemoteSyncChangeDiff | undefined;
};

function ChangeSummary({ item, diff }: ChangeSummaryProps) {
  return (
    <Stack gap="lg" className={S.scroll}>
      <Section title={t`What changed`}>
        <ChangeSummaryList item={item} />
      </Section>
      <Section title={t`Who changed it`}>
        {item.changed_by.length > 0 ? (
          <Stack gap="sm">
            {item.changed_by.map((editor) => (
              <Group key={editor.id} gap="sm" wrap="nowrap">
                <UserAvatar user={editor} className={S.avatar} />
                <Stack gap={0} miw={0}>
                  <Text fw="bold" truncate>
                    {getEditorName(editor)}
                  </Text>
                  <Text fz="sm" c="text-secondary">
                    {editor.count === 1
                      ? t`1 edit, last ${getRelativeTime(editor.last_changed_at)}`
                      : t`${editor.count} edits, last ${getRelativeTime(editor.last_changed_at)}`}
                  </Text>
                </Stack>
              </Group>
            ))}
          </Stack>
        ) : (
          <Text c="text-secondary">
            {t`This kind of item doesn't keep an edit history, so there's no record of who changed it.`}
          </Text>
        )}
      </Section>
      {diff != null && diff.resources.length > 0 && (
        <Section title={t`Other files`}>
          <ResourceList resources={diff.resources} />
        </Section>
      )}
    </Stack>
  );
}

type ChangeSummaryListProps = {
  item: RemoteSyncDirtyItem;
};

function ChangeSummaryList({ item }: ChangeSummaryListProps) {
  if (item.summary.length === 0) {
    return (
      <Text c="text-secondary">
        {t`Nothing visible changed. The YAML tab has the details.`}
      </Text>
    );
  }

  return (
    <Stack gap="sm" component="ul" className={S.summaryList}>
      {item.summary.map((line, index) => (
        <SummaryLine key={index} line={line} component="li" />
      ))}
    </Stack>
  );
}

type ResourceListProps = {
  resources: RemoteSyncFileDiff[];
};

function ResourceList({ resources }: ResourceListProps) {
  return (
    <Stack gap={6}>
      {resources.map((resource) => (
        <Group key={resource.name} gap="sm" wrap="nowrap">
          <Icon name="document" c="text-secondary" size={14} />
          <Text>{resource.name}</Text>
        </Group>
      ))}
    </Stack>
  );
}

type SectionProps = {
  title: string;
  children: React.ReactNode;
};

function Section({ title, children }: SectionProps) {
  return (
    <Stack gap="sm">
      <Text fz="xs" fw="bold" c="text-secondary" tt="uppercase">
        {title}
      </Text>
      {children}
    </Stack>
  );
}

type LineCountsLabelProps = {
  lineCounts: LineCounts;
};

function LineCountsLabel({ lineCounts }: LineCountsLabelProps) {
  return (
    <Group gap={4} wrap="nowrap" fz="xs">
      <Text component="span" fz="xs" className={S.added}>
        {`+${lineCounts.added}`}
      </Text>
      <Text component="span" fz="xs" className={S.removed}>
        {`−${lineCounts.removed}`}
      </Text>
    </Group>
  );
}
