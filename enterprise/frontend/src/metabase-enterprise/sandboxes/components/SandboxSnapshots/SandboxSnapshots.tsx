import { useState } from "react";
import { t } from "ttag";

import { useCopySandboxQuestionsMutation } from "metabase/api";
import { getErrorMessage } from "metabase/api/utils/errors";
import { Link } from "metabase/common/components/Link";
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
} from "metabase/ui";
import * as Urls from "metabase/urls";
import type {
  CardId,
  CopySandboxQuestionsResponse,
  DatabaseId,
  DatasetQuery,
  SandboxQuestion,
} from "metabase-types/api";

import type { SandboxQueryDraft } from "../../types";
import { SandboxQueryPreview } from "../SandboxQueryPreview";

import {
  canReread,
  getAlsoRereadIds,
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
  const [viewedId, setViewedId] = useState<CardId | null>(null);
  const [rereadIds, setRereadIds] = useState<CardId[] | null>(null);
  const [copySandboxQuestions, copy] = useCopySandboxQuestionsMutation();

  if (snapshots.length === 0) {
    return null;
  }

  const changedIds = snapshots.filter(canReread).map(({ id }) => id);

  const startReread = (ids: CardId[]) => {
    setRereadIds(ids);
    copySandboxQuestions({ reread_ids: ids, query });
  };

  const closeConfirmation = () => {
    setRereadIds(null);
    copy.reset();
  };

  const confirmReread = (reread: RereadCopies) => {
    onReread({
      query: reread.query,
      questions: getRereadSnapshots(snapshots, reread),
    });
    closeConfirmation();
  };

  return (
    <Stack gap="sm" data-testid="sandbox-snapshots">
      <Group justify="space-between">
        <Text fw="bold">{t`Built on`}</Text>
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
            reread={getRereadCopies(copy.data)}
            error={
              copy.isError
                ? getErrorMessage(copy.error, t`An error occurred.`)
                : null
            }
            onCancel={closeConfirmation}
            onConfirm={confirmReread}
          />
        )}
      </Modal>
    </Stack>
  );
}

type RereadCopies = CopySandboxQuestionsResponse & { query: DatasetQuery };

const getRereadCopies = (
  response: CopySandboxQuestionsResponse | undefined,
): RereadCopies | null =>
  response?.query != null ? { ...response, query: response.query } : null;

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
  reread: RereadCopies | null;
  error: string | null;
  onCancel: () => void;
  onConfirm: (reread: RereadCopies) => void;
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

  const getNames = (questions: SandboxQuestion[], ids: CardId[] = []) =>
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
        names={getNames(snapshots, getAlsoRereadIds(reread, rereadIds))}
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
