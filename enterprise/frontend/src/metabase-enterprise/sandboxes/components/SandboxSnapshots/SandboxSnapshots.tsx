import { useId, useState } from "react";
import { t } from "ttag";

import { useRereadSandboxSnapshotsMutation } from "metabase/api";
import { getErrorMessage } from "metabase/api/utils/errors";
import { Link } from "metabase/common/components/Link";
import { useMetadataProvider } from "metabase/metadata-store";
import {
  Alert,
  Badge,
  Box,
  Button,
  Center,
  Group,
  Icon,
  Loader,
  Modal,
  Stack,
  Text,
  Title,
} from "metabase/ui";
import * as Urls from "metabase/urls";
import * as Lib from "metabase-lib";
import type {
  CardId,
  DatabaseId,
  DatasetQuery,
  RereadSandboxSnapshotsResponse,
  SandboxQuestion,
} from "metabase-types/api";

import type { SandboxQueryDraft } from "../../types";
import { SandboxQueryPreview } from "../SandboxQueryPreview";

import {
  canReread,
  getAlsoReplacedIds,
  getRereadSnapshots,
  getSnapshotRows,
  hasNoOriginal,
} from "./utils";

const DEPTH_INDENT_PX = 24;

export type SandboxSnapshotsProps = {
  databaseId: DatabaseId;
  query: DatasetQuery;
  snapshots: SandboxQuestion[];
  /** Called when the admin confirms a re-read. The fresh copies exist by then, and no sandbox uses them yet. */
  onReread: (reread: SandboxQueryDraft) => void;
};

export function SandboxSnapshots({
  databaseId,
  query,
  snapshots,
  onReread,
}: SandboxSnapshotsProps) {
  const headingId = useId();
  const metadataProvider = useMetadataProvider(databaseId);
  const [viewedId, setViewedId] = useState<CardId | null>(null);
  const [rereadIds, setRereadIds] = useState<CardId[] | null>(null);
  const [rereadSandboxSnapshots, rereadResult] =
    useRereadSandboxSnapshotsMutation();

  if (snapshots.length === 0) {
    return null;
  }

  const changedIds = snapshots.filter(canReread).map(({ id }) => id);

  const startReread = (ids: CardId[]) => {
    setRereadIds(ids);
    rereadSandboxSnapshots({ query, snapshot_ids: ids });
  };

  const closeConfirmation = () => {
    setRereadIds(null);
    rereadResult.reset();
  };

  const confirmReread = (
    reread: RereadSandboxSnapshotsResponse,
    ids: CardId[],
  ) => {
    const queryIds = Lib.allSourceCardIds(
      Lib.fromJsQuery(metadataProvider, reread.query),
    );
    onReread({
      query: reread.query,
      questions: getRereadSnapshots(snapshots, reread, ids, queryIds),
    });
    closeConfirmation();
  };

  return (
    <Stack
      component="section"
      gap="sm"
      aria-labelledby={headingId}
      data-testid="sandbox-snapshots"
    >
      <Group justify="space-between">
        <Title order={4} id={headingId}>{t`Built on`}</Title>
        <Button
          size="compact-sm"
          leftSection={<Icon name="refresh" />}
          disabled={changedIds.length === 0}
          onClick={() => startReread(changedIds)}
        >
          {t`Re-read changed questions (${changedIds.length})`}
        </Button>
      </Group>
      <Text size="sm" c="text-secondary">
        {t`This sandbox uses its own copies of these questions. Editing the originals doesn't change what this group sees until you re-read them and save your changes.`}
      </Text>
      <Stack gap="xs" role="list" aria-label={t`Copied questions`}>
        {getSnapshotRows(snapshots).map(({ snapshot, depth }) => (
          <Stack
            key={snapshot.id}
            gap="xs"
            pl={depth * DEPTH_INDENT_PX}
            role="listitem"
            aria-level={depth + 1}
            aria-label={snapshot.name}
          >
            <Group justify="space-between" wrap="nowrap">
              <Group gap="xs" wrap="nowrap">
                <Icon name={depth > 0 ? "arrow_split" : "table2"} />
                <SnapshotName snapshot={snapshot} />
              </Group>
              <Group gap="xs" wrap="nowrap">
                <SnapshotStateMark snapshot={snapshot} />
                {snapshot.query != null && (
                  <Button
                    size="compact-sm"
                    onClick={() =>
                      setViewedId(viewedId === snapshot.id ? null : snapshot.id)
                    }
                  >
                    {viewedId === snapshot.id ? t`Hide query` : t`View query`}
                  </Button>
                )}
                {canReread(snapshot) && (
                  <Button
                    size="compact-sm"
                    onClick={() => startReread([snapshot.id])}
                  >
                    {t`Re-read`}
                  </Button>
                )}
              </Group>
            </Group>
            {snapshot.reread_error != null && (
              <Text size="sm" c="feedback-negative">
                {t`This question can't be re-read now: ${snapshot.reread_error.message}`}
              </Text>
            )}
            {viewedId === snapshot.id && snapshot.query != null && (
              <SandboxQueryPreview
                databaseId={databaseId}
                query={snapshot.query}
                snapshotIds={snapshots.map(({ id }) => id)}
              />
            )}
          </Stack>
        ))}
      </Stack>
      <Modal
        opened={rereadIds != null}
        title={t`Re-read changed questions?`}
        onClose={closeConfirmation}
      >
        {rereadIds != null && (
          <RereadConfirmation
            snapshots={snapshots}
            rereadIds={rereadIds}
            reread={rereadResult.data ?? null}
            error={
              rereadResult.isError
                ? getErrorMessage(rereadResult.error, t`An error occurred.`)
                : null
            }
            onCancel={closeConfirmation}
            onConfirm={(reread) => confirmReread(reread, rereadIds)}
          />
        )}
      </Modal>
    </Stack>
  );
}

function SnapshotName({ snapshot }: { snapshot: SandboxQuestion }) {
  const sourceQuestionId = hasNoOriginal(snapshot)
    ? null
    : snapshot.source_question_id;
  if (sourceQuestionId == null) {
    return <Text fw="bold">{snapshot.name}</Text>;
  }
  return (
    <Link
      to={Urls.card({ id: sourceQuestionId, type: snapshot.type })}
      target="_blank"
      variant="brandBold"
    >
      {snapshot.name}
    </Link>
  );
}

function SnapshotStateMark({ snapshot }: { snapshot: SandboxQuestion }) {
  if (snapshot.state === "changed") {
    return <Badge color="warning">{t`Original has changed`}</Badge>;
  }
  if (snapshot.state === "archived") {
    return <Badge color="negative">{t`Original was archived`}</Badge>;
  }
  if (snapshot.state === "deleted") {
    return <Badge color="negative">{t`Original was deleted`}</Badge>;
  }
  return null;
}

type RereadConfirmationProps = {
  snapshots: SandboxQuestion[];
  rereadIds: CardId[];
  reread: RereadSandboxSnapshotsResponse | null;
  error: string | null;
  onCancel: () => void;
  onConfirm: (reread: RereadSandboxSnapshotsResponse) => void;
};

function RereadConfirmation({
  snapshots,
  rereadIds,
  reread,
  error,
  onCancel,
  onConfirm,
}: RereadConfirmationProps) {
  if (error != null) {
    return (
      <Stack>
        <Alert color="error" icon={<Icon name="warning" />}>
          {error}
        </Alert>
        <Group justify="flex-end">
          <Button onClick={onCancel}>{t`Cancel`}</Button>
        </Group>
      </Stack>
    );
  }

  if (reread == null) {
    return (
      <Center>
        <Loader />
      </Center>
    );
  }

  const { rereadBelow, repointed } = getAlsoReplacedIds(
    snapshots,
    reread,
    rereadIds,
  );
  const getNames = (questions: SandboxQuestion[], ids: CardId[]) =>
    questions
      .filter((question) => ids.includes(question.id))
      .map((question) => question.name);

  return (
    <Stack>
      <Text>
        {t`This sandbox will use fresh copies of these questions. Nothing changes for this group until you save your changes to permissions.`}
      </Text>
      <NameList
        label={t`Questions to re-read`}
        names={getNames(snapshots, rereadIds)}
      />
      <NameList
        label={t`Also re-read, because the questions above use them`}
        names={getNames(snapshots, rereadBelow)}
      />
      <NameList
        label={t`Not re-read, but changed to use the fresh copies`}
        names={getNames(snapshots, repointed)}
      />
      <NameList
        label={t`Copies added`}
        names={getNames(reread.questions, reread.added)}
      />
      <NameList
        label={t`Copies dropped`}
        names={getNames(snapshots, reread.dropped)}
      />
      <Group justify="flex-end">
        <Button onClick={onCancel}>{t`Cancel`}</Button>
        <Button variant="filled" onClick={() => onConfirm(reread)}>
          {t`Re-read`}
        </Button>
      </Group>
    </Stack>
  );
}

function NameList({ label, names }: { label: string; names: string[] }) {
  if (names.length === 0) {
    return null;
  }
  return (
    <Stack gap="xs">
      <Text fw="bold">{label}</Text>
      <Box component="ul" role="list" aria-label={label} m={0} pl="lg">
        {names.map((name, index) => (
          <li key={index}>{name}</li>
        ))}
      </Box>
    </Stack>
  );
}
