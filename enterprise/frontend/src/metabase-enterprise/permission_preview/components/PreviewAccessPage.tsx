import { useCallback, useEffect, useState } from "react";
import { t } from "ttag";

import { PermissionsEditorEmptyState } from "metabase/admin/permissions/components/PermissionsEditor";
import { PermissionsPageLayout } from "metabase/admin/permissions/components/PermissionsPageLayout";
import { getErrorMessage } from "metabase/api/utils";
import { useIsSmallScreen } from "metabase/common/hooks/use-is-small-screen";
import { getLinkText } from "metabase/embedding/permission-preview/item";
import { Box, Flex, Loader, Text } from "metabase/ui";
import { getBasename } from "metabase/utils/basename";
import {
  getPermissionPreviewSessionUrl,
  useEndPermissionPreviewMutation,
  useStartPermissionPreviewMutation,
} from "metabase-enterprise/api";
import type { PermissionPreviewSession, User } from "metabase-types/api";

import { PreviewBand } from "./PreviewBand";
import { PreviewEnded } from "./PreviewEnded";
import { PreviewFrame } from "./PreviewFrame";
import { PreviewSidebar } from "./PreviewSidebar";

interface PreviewAccessPageProps {
  /** The frame's item (`question/12`) to open once a person is picked. */
  initialItem?: string | null;
}

export function PreviewAccessPage({
  initialItem = null,
}: PreviewAccessPageProps) {
  const [user, setUser] = useState<User | null>(null);
  const isSmallScreen = useIsSmallScreen();

  return (
    <PermissionsPageLayout tab="preview-access">
      {isSmallScreen ? (
        <PermissionsEditorEmptyState
          icon="eye"
          message={t`Use a bigger screen to preview access`}
        />
      ) : (
        <>
          <PreviewSidebar selectedUserId={user?.id} onSelect={setUser} />
          <Flex flex={1} miw={0} mih={0} h="100%">
            {user ? (
              <Preview user={user} initialItem={initialItem} />
            ) : (
              <PermissionsEditorEmptyState
                icon="eye"
                message={t`Select a user or group to see what they can open`}
              />
            )}
          </Flex>
        </>
      )}
    </PermissionsPageLayout>
  );
}

interface PreviewProps {
  user: User;
  initialItem: string | null;
}

// One component for every person picked, so the open item stays when the person changes.
function Preview({ user, initialItem }: PreviewProps) {
  const [startPreview] = useStartPermissionPreviewMutation();
  const [endPreview] = useEndPermissionPreviewMutation();
  const [session, setSession] = useState<PermissionPreviewSession | null>(null);
  const [isEnded, setIsEnded] = useState(false);
  const [restartCount, setRestartCount] = useState(0);
  const [refusal, setRefusal] = useState<string | null>(null);
  const [item, setItem] = useState(initialItem);
  const [openCount, setOpenCount] = useState(0);
  const [shownFrameKey, setShownFrameKey] = useState<string | null>(null);

  useEffect(() => {
    let isCurrent = true;
    let startedSession: PermissionPreviewSession | null = null;

    setRefusal(null);
    setIsEnded(false);

    startPreview({ user_id: user.id })
      .unwrap()
      .then((started) => {
        if (isCurrent) {
          startedSession = started;
          setSession(started);
        } else {
          endPreview(started.id);
        }
      })
      .catch((error) => {
        if (isCurrent) {
          setRefusal(
            getErrorMessage(error, t`This preview couldn't be started.`),
          );
        }
      });

    return () => {
      isCurrent = false;
      setSession(null);
      if (startedSession) {
        endPreview(startedSession.id);
      }
    };
  }, [user.id, restartCount, startPreview, endPreview]);

  useEffect(() => {
    if (!session) {
      return;
    }
    const timeLeftMs = Date.parse(session.expires_at) - Date.now();
    const timeout = setTimeout(() => setIsEnded(true), Math.max(0, timeLeftMs));

    return () => clearTimeout(timeout);
  }, [session]);

  useEffect(() => {
    if (!session) {
      return;
    }
    const sessionId = session.id;

    // The page is gone before a request of the API client could finish
    function handlePageHide() {
      fetch(`${getBasename()}${getPermissionPreviewSessionUrl(sessionId)}`, {
        method: "DELETE",
        keepalive: true,
      });
    }

    window.addEventListener("pagehide", handlePageHide);
    return () => window.removeEventListener("pagehide", handlePageHide);
  }, [session]);

  const handleLocationChange = useCallback(
    (openItem: string) => setItem(openItem),
    [],
  );

  // The frame loads again for each question the address box opens.
  function handleOpenQuestion(openItem: string) {
    setItem(openItem);
    setOpenCount((count) => count + 1);
  }

  const name = user.common_name;
  const frameKey = session ? `${session.id}:${openCount}` : null;
  const isFrameShown = frameKey != null && shownFrameKey === frameKey;
  const isLoading = item != null && !refusal && !isEnded && !isFrameShown;

  return (
    <Flex flex={1} direction="column" miw={0} p="md" gap="sm">
      {refusal ? (
        <Text c="feedback-negative" fz="md">
          {refusal}
        </Text>
      ) : (
        <PreviewBand
          user={user}
          isStarted={session != null}
          linkText={item == null ? "" : getLinkText(item)}
          frameKey={frameKey}
          onOpenQuestion={handleOpenQuestion}
        />
      )}
      <Box
        flex={1}
        mih={0}
        pos="relative"
        bdrs="md"
        style={{
          border: "1px solid var(--mb-color-border-neutral-strong)",
          overflow: "hidden",
        }}
      >
        {session && !isEnded && item != null && (
          <PreviewFrame
            key={frameKey}
            token={session.token}
            name={name}
            initialItem={item}
            onContentShown={() => setShownFrameKey(frameKey)}
            onLocationChange={handleLocationChange}
          />
        )}
        {isEnded && (
          <PreviewEnded
            onPreviewAgain={() => setRestartCount((count) => count + 1)}
          />
        )}
        {item == null && !refusal && !isEnded && (
          <Flex h="100%">
            <PermissionsEditorEmptyState
              icon="eye"
              message={t`Paste a question's link to see it as ${name}`}
            />
          </Flex>
        )}
        {isLoading && (
          <Flex
            pos="absolute"
            inset={0}
            direction="column"
            align="center"
            justify="center"
            gap="md"
            bg="background_page-primary"
            style={{ zIndex: 1 }}
          >
            <Loader />
            <Text c="text-secondary">
              {session ? t`Loading ${name}'s view…` : t`Loading…`}
            </Text>
          </Flex>
        )}
      </Box>
    </Flex>
  );
}
