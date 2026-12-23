import { type ReactNode, useState } from "react";
import { t } from "ttag";

import { getErrorMessage } from "metabase/api/utils";
import { ConfirmModal } from "metabase/common/components/ConfirmModal";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { Link } from "metabase/router";
import {
  ActionIcon,
  Box,
  Group,
  Icon,
  Stack,
  Text,
  Tooltip,
} from "metabase/ui";
import {
  useGetRemoteSyncChangeDiffQuery,
  useRevertRemoteSyncChangeMutation,
} from "metabase-enterprise/api";
import type {
  RemoteSyncDirtyItem,
  RemoteSyncFileDiff,
} from "metabase-types/api";

import { getItemUrl } from "../../../utils";
import { EditorAvatars } from "../EditorAvatars";
import { SummaryLine } from "../SummaryLine";
import type { ChangeType } from "../change-type";

import S from "./ChangeDetails.module.css";
import { YamlDiff } from "./YamlDiff";
import { YamlDiffSkeleton } from "./YamlDiffSkeleton";
import { getMovedFilePath, getNewFilePath } from "./file-path";
import {
  getChangeIcon,
  getChangeTypeName,
  getEditorNames,
  getEmptySummary,
  getRevertMessage,
} from "./utils";

type ChangeDetailsProps = {
  item: RemoteSyncDirtyItem;
  /** Missing until it has loaded */
  type: ChangeType | undefined;
};

/**
 * What changed in a synced item since the last push: what the change does and who made it, then the diff of its YAML,
 * with a way to revert it.
 */
export function ChangeDetails({ item, type }: ChangeDetailsProps) {
  const { data: diff, error } = useGetRemoteSyncChangeDiffQuery({
    key: item.key,
  });

  return (
    <Stack gap="lg">
      <DetailsHeader item={item} type={type} />
      {/* Makes up for the space that the taller buttons add between the title and this section */}
      <Box mb="md">
        <Section title={t`What changed`}>
          <ChangeSummary item={item} />
        </Section>
      </Box>
      {diff != null ? (
        <YamlDiff
          path={diff.path ?? getNewFilePath(item, diff)}
          newPath={getMovedFilePath(item, diff)}
          before={diff.before ?? ""}
          after={diff.after ?? ""}
        />
      ) : error != null ? (
        <LoadingAndErrorWrapper loading={false} error={error} />
      ) : (
        <YamlDiffSkeleton />
      )}
      {diff != null && diff.resources.length > 0 && (
        <Section title={t`Other files`}>
          <ResourceList resources={diff.resources} />
        </Section>
      )}
    </Stack>
  );
}

type DetailsHeaderProps = {
  item: RemoteSyncDirtyItem;
  type: ChangeType | undefined;
};

function DetailsHeader({ item, type }: DetailsHeaderProps) {
  const url = getItemUrl(item);

  return (
    <Group gap="sm" wrap="nowrap">
      <Icon
        name={getChangeIcon(item, type)}
        c="text-secondary"
        style={{ flexShrink: 0 }}
      />
      <Group gap="sm" align="baseline" wrap="nowrap" miw={0}>
        <Text fw="bold" fz="lg" truncate>
          {item.name}
        </Text>
        {type && (
          <Text c="text-secondary" style={{ flexShrink: 0 }}>
            {`· ${getChangeTypeName(type)}`}
          </Text>
        )}
      </Group>
      <Group gap="xs" ml="auto" wrap="nowrap">
        {url != null && (
          <Tooltip label={t`Open in a new tab`}>
            <ActionIcon
              component={Link}
              to={url}
              target="_blank"
              aria-label={t`Open in a new tab`}
            >
              <Icon name="external" />
            </ActionIcon>
          </Tooltip>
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
      <Tooltip label={t`Revert`}>
        <ActionIcon
          aria-label={t`Revert`}
          onClick={() => setIsConfirming(true)}
        >
          <Icon name="revert" />
        </ActionIcon>
      </Tooltip>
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
};

function ChangeSummary({ item }: ChangeSummaryProps) {
  if (item.summary.length === 0) {
    return (
      <Group justify="space-between" gap="sm" wrap="nowrap">
        <Text c="text-secondary">{getEmptySummary(item)}</Text>
        <EditorAvatars editors={item.changed_by} />
      </Group>
    );
  }

  return (
    <Stack gap="sm" component="ul" className={S.summaryList}>
      {item.summary.map((line, index) => (
        // The API says who changed the item, not who made each part of the change
        <SummaryLine key={index} line={line} editors={item.changed_by} />
      ))}
    </Stack>
  );
}

type ResourceListProps = {
  resources: RemoteSyncFileDiff[];
};

function ResourceList({ resources }: ResourceListProps) {
  return (
    <Stack gap="xs">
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
  children: ReactNode;
};

function Section({ title, children }: SectionProps) {
  return (
    <Stack gap="sm">
      <Text fz="sm" fw="bold" c="text-secondary">
        {title}
      </Text>
      {children}
    </Stack>
  );
}
