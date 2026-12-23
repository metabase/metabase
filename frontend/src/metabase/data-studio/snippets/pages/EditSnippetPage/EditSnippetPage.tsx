import { sql } from "@codemirror/lang-sql";
import { useLayoutEffect, useMemo, useState } from "react";
import { usePreviousDistinct } from "react-use";
import { t } from "ttag";

import {
  skipToken,
  useGetSnippetQuery,
  useUpdateSnippetMutation,
} from "metabase/api";
import { getErrorMessage } from "metabase/api/utils";
import { CodeMirror } from "metabase/common/components/CodeMirror";
import { EntityCreationInfo } from "metabase/common/components/EntityCreationInfo";
import { NotFound } from "metabase/common/components/ErrorPages";
import { LeaveRouteConfirmModal } from "metabase/common/components/LeaveConfirmModal";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import { CodeEditorSkeleton } from "metabase/common/data-studio/components/PageSkeleton";
import { PaneHeaderActions } from "metabase/common/data-studio/components/PaneHeader";
import { useToast } from "metabase/common/hooks";
import { getIsCurrentWorktreeReadOnly } from "metabase/common/remote-sync/selectors";
import { useSelector } from "metabase/redux";
import { useParams } from "metabase/router";
import { Alert, Card, Center, Flex, Skeleton, Stack } from "metabase/ui";
import * as Urls from "metabase/urls";

import { SnippetHeader } from "../../components/SnippetHeader";
import { SnippetPageSkeleton } from "../../components/SnippetPageSkeleton";

import S from "./EditSnippetPage.module.css";
import { SnippetDescriptionSection } from "./SnippetDescriptionSection";

type EditSnippetPageParams = {
  snippetId: string;
};

export function EditSnippetPage() {
  const params = useParams<EditSnippetPageParams>();
  const snippetId = Urls.extractEntityId(params.snippetId);
  const [sendToast] = useToast();
  const remoteSyncReadOnly = useSelector(getIsCurrentWorktreeReadOnly);

  const {
    data: snippet,
    isLoading,
    error,
  } = useGetSnippetQuery(snippetId ?? skipToken);

  const [content, setContent] = useState(snippet?.content ?? "");
  const [updateSnippet, { isLoading: isSaving }] = useUpdateSnippetMutation();
  const isReadOnly = remoteSyncReadOnly || !!snippet?.archived;

  const isDirty = useMemo(
    () => snippet != null && content !== snippet.content,
    [content, snippet],
  );

  const previousSnippet = usePreviousDistinct(snippet);
  useLayoutEffect(() => {
    if (snippet && previousSnippet?.id !== snippet.id) {
      setContent(snippet.content);
    }
  }, [snippet, previousSnippet]);

  const handleSave = async () => {
    if (!snippet) {
      return;
    }

    const { error } = await updateSnippet({
      id: snippet.id,
      content,
    });

    if (error) {
      sendToast({
        message: getErrorMessage(error, t`Failed to update snippet content`),
        variant: "negative",
      });
    } else {
      sendToast({
        message: t`Snippet content updated`,
        icon: "check",
      });
    }
  };

  const handleCancel = () => {
    if (snippet) {
      setContent(snippet.content);
    }
  };

  const extensions = useMemo(() => [sql()], []);

  if (!snippetId) {
    return <NotFound />;
  }

  if (isLoading) {
    return <EditSnippetPageSkeleton />;
  }

  if (error || !snippet) {
    return (
      <Center h="100%">
        <LoadingAndErrorWrapper error={error} />
      </Center>
    );
  }

  return (
    <>
      <PageContainer pos="relative" data-testid="edit-snippet-page" gap="lg">
        <SnippetHeader
          snippet={snippet}
          actions={
            <PaneHeaderActions
              isValid={true}
              isDirty={isDirty}
              isSaving={isSaving}
              onSave={handleSave}
              onCancel={handleCancel}
            />
          }
        />
        {isReadOnly && (
          <Alert
            size="compact"
            className={S.flexStart}
            color="warning"
            title={
              snippet?.archived
                ? t`This snippet is archived and cannot be edited. Unarchive it to edit.`
                : t`This snippet is not editable because synced content is read-only here.`
            }
            w="auto"
          />
        )}
        <Flex flex={1} w="100%" gap="sm" mt="lg">
          <Card
            withBorder
            p={0}
            w="100%"
            flex={1}
            style={{
              overflow: "hidden",
            }}
          >
            <CodeMirror
              value={content}
              onChange={setContent}
              extensions={extensions}
              height="100%"
              className={S.editor}
              data-testid="snippet-editor"
              editable={!isReadOnly}
              readOnly={isReadOnly}
              basicSetup={{
                lineNumbers: true,
                foldGutter: true,
                highlightActiveLineGutter: true,
                highlightActiveLine: true,
              }}
            />
          </Card>
          <Stack p="lg" gap="xl" flex="0 0 20rem">
            <SnippetDescriptionSection
              snippet={snippet}
              isDisabled={isReadOnly}
            />
            <EntityCreationInfo
              createdAt={snippet.created_at}
              creator={snippet.creator}
            />
          </Stack>
        </Flex>
      </PageContainer>
      <LeaveRouteConfirmModal
        key={snippetId}
        isEnabled={isDirty && !isSaving}
      />
    </>
  );
}

function EditSnippetPageSkeleton() {
  return (
    <SnippetPageSkeleton gap="lg">
      <Flex flex={1} w="100%" gap="sm" mt="lg">
        <CodeEditorSkeleton />
        <Stack p="lg" gap="xl" flex="0 0 20rem">
          <Skeleton h={14} w="60%" radius="xs" />
          <Stack gap="sm">
            <Skeleton h={12} w="80%" radius="xs" />
            <Skeleton h={12} w="70%" radius="xs" />
          </Stack>
        </Stack>
      </Flex>
    </SnippetPageSkeleton>
  );
}
