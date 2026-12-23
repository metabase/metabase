import { useCallback, useEffect, useState } from "react";
import { t } from "ttag";

import { PermissionsEditorEmptyState } from "metabase/admin/permissions/components/PermissionsEditor";
import { PermissionsPageLayout } from "metabase/admin/permissions/components/PermissionsPageLayout";
import {
  skipToken,
  useGetUserQuery,
  useListPermissionsGroupsQuery,
} from "metabase/api";
import { getErrorMessage } from "metabase/api/utils";
import { useIsSmallScreen } from "metabase/common/hooks/use-is-small-screen";
import {
  ALL_COLLECTIONS_ITEM,
  NOT_FOUND_ITEM,
  getLinkText,
} from "metabase/embedding/permission-preview/item";
import { useLocation, useNavigate } from "metabase/router";
import { useSetting } from "metabase/settings";
import { Box, Flex, Loader, Text, useColorScheme } from "metabase/ui";
import { getBasename } from "metabase/utils/basename";
import {
  getPermissionPreviewSessionUrl,
  useEndPermissionPreviewMutation,
  useListTenantsQuery,
  useStartPermissionPreviewMutation,
} from "metabase-enterprise/api";
import type { PermissionPreviewSession } from "metabase-types/api";

import { getItemLink, setItemLink } from "../utils/item-url";
import {
  type TargetLink,
  getAttributeValues,
  getTargetLink,
  setAttributeValues,
  setTargetLink,
} from "../utils/preview-url";
import { useIsWideScreen } from "../utils/use-is-wide-screen";

import { AttributeBar } from "./AttributeBar";
import { DelayedContent } from "./DelayedContent";
import { ExplainAccess } from "./ExplainAccess/ExplainAccess";
import { PreviewEnded } from "./PreviewEnded";
import { PreviewFrame } from "./PreviewFrame";
import {
  type PreviewTab,
  PreviewTargetSidebar,
  isPreviewable,
  isPreviewableGroup,
} from "./PreviewTargetSidebar";
import { PreviewToolbar } from "./PreviewToolbar";
import type { PreviewTarget } from "./types";

export function PreviewAccessPage() {
  const location = useLocation();
  const navigate = useNavigate();
  const [link] = useState(() =>
    getTargetLink(new URLSearchParams(location.search)),
  );
  const { linkedTarget, isLinkLoading } = useLinkedTarget(link);
  const [pickedTarget, setPickedTarget] = useState<PreviewTarget | null>(null);
  const target = pickedTarget ?? linkedTarget;
  const [attributes, setAttributes] = useState<Record<string, string>>(() =>
    getAttributeValues(new URLSearchParams(location.search)),
  );
  const isSmallScreen = useIsSmallScreen();

  // Values picked for a group don't follow to another row.
  function handleSelect(picked: PreviewTarget) {
    const params = new URLSearchParams(location.search);
    if (!target || !isSameTarget(picked, target)) {
      setAttributes({});
      setAttributeValues(params, {});
    }
    setPickedTarget(picked);
    setTargetLink(params, picked);
    navigate(`${location.pathname}?${params}`, { replace: true });
  }

  function handleApplyAttribute(name: string, value: string) {
    // New attributes restart the preview, so an unchanged value must not make them.
    if (value === (attributes[name] ?? "")) {
      return;
    }
    const { [name]: _replaced, ...others } = attributes;
    const nextAttributes = value ? { ...others, [name]: value } : others;
    const params = new URLSearchParams(location.search);
    setAttributes(nextAttributes);
    setAttributeValues(params, nextAttributes);
    navigate(`${location.pathname}?${params}`, { replace: true });
  }

  return (
    <PermissionsPageLayout tab="preview-access">
      {isSmallScreen ? (
        <PermissionsEditorEmptyState
          icon="eye"
          message={t`Use a bigger screen to preview access`}
        />
      ) : (
        <>
          <PreviewTargetSidebar
            // Remount once the linked person loads, so a tenant user's link opens on Tenant users
            key={isLinkLoading ? "loading" : "loaded"}
            initialTab={getInitialTab(link, linkedTarget)}
            target={target}
            onSelect={handleSelect}
          />
          <Flex flex={1} miw={0} mih={0} h="100%">
            {target ? (
              <Preview
                target={target}
                attributes={attributes}
                onApplyAttribute={handleApplyAttribute}
              />
            ) : isLinkLoading ? (
              <Box flex={1} pos="relative">
                <FrameLoading text={t`Loading…`} />
              </Box>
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

/** The user or group the page's URL names, or `null` while it loads and when it names no one who can be previewed. */
function useLinkedTarget(link: TargetLink | null): {
  linkedTarget: PreviewTarget | null;
  isLinkLoading: boolean;
} {
  const hasTenants = useSetting("use-tenants");
  const { data: user, isLoading: isUserLoading } = useGetUserQuery(
    link?.kind === "user" ? link.id : skipToken,
  );
  const { data: tenants, isLoading: areTenantsLoading } = useListTenantsQuery(
    { status: "active" },
    { skip: link?.kind !== "user" || !hasTenants },
  );
  const { data: groups, isLoading: areGroupsLoading } =
    useListPermissionsGroupsQuery({}, { skip: link?.kind !== "group" });
  const isLinkLoading = isUserLoading || areTenantsLoading || areGroupsLoading;

  if (link?.kind === "user" && user) {
    const tenantNames = new Map(
      tenants?.data.map((tenant) => [tenant.id, tenant.name]),
    );
    const isUserPreviewable =
      user.is_active && isPreviewable(user, tenantNames);
    return {
      linkedTarget: isUserPreviewable ? { kind: "user", user } : null,
      isLinkLoading,
    };
  }
  const group = groups?.find((group) => group.id === link?.id);
  if (link?.kind === "group" && group && isPreviewableGroup(group)) {
    return { linkedTarget: { kind: "group", group }, isLinkLoading };
  }
  return { linkedTarget: null, isLinkLoading };
}

function getInitialTab(
  link: TargetLink | null,
  linkedTarget: PreviewTarget | null,
): PreviewTab {
  if (link?.kind === "group") {
    return "group";
  }
  const isTenantUser =
    linkedTarget?.kind === "user" && Boolean(linkedTarget.user.tenant_id);
  return isTenantUser ? "tenant-user" : "user";
}

function isSameTarget(first: PreviewTarget, second: PreviewTarget) {
  return (
    first.kind === second.kind && getTargetId(first) === getTargetId(second)
  );
}

function getTargetId(target: PreviewTarget) {
  return target.kind === "user" ? target.user.id : target.group.id;
}

function getStartRequest(
  kind: PreviewTarget["kind"],
  id: number,
  attributes: Record<string, string>,
) {
  if (kind === "user") {
    return { user_id: id };
  }
  return Object.keys(attributes).length > 0
    ? { group_id: id, attributes }
    : { group_id: id };
}

interface PreviewProps {
  target: PreviewTarget;
  attributes: Record<string, string>;
  onApplyAttribute: (name: string, value: string) => void;
}

// One component for every user or group picked, so the open item stays when the pick changes.
function Preview({ target, attributes, onApplyAttribute }: PreviewProps) {
  const location = useLocation();
  const navigate = useNavigate();
  const [startPreview] = useStartPermissionPreviewMutation();
  const [endPreview] = useEndPermissionPreviewMutation();
  const [session, setSession] = useState<PermissionPreviewSession | null>(null);
  const [isEnded, setIsEnded] = useState(false);
  const [restartCount, setRestartCount] = useState(0);
  const [refusal, setRefusal] = useState<string | null>(null);
  const [item, setItem] = useState(() =>
    getItemLink(new URLSearchParams(location.search)),
  );
  const [linkText, setLinkText] = useState(() => getLinkText(item));
  const [openCount, setOpenCount] = useState(0);
  const [shownFrameKey, setShownFrameKey] = useState<string | null>(null);
  const [isExplainOpen, setIsExplainOpen] = useState(false);
  const isWide = useIsWideScreen();
  const { resolvedColorScheme } = useColorScheme();
  const targetKind = target.kind;
  const targetId = getTargetId(target);

  useEffect(() => {
    let isCurrent = true;
    let startedSession: PermissionPreviewSession | null = null;

    setRefusal(null);
    setIsEnded(false);

    startPreview(getStartRequest(targetKind, targetId, attributes))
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
  }, [
    targetKind,
    targetId,
    attributes,
    restartCount,
    startPreview,
    endPreview,
  ]);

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

    // The browser's Back button can bring the page back as it was left, after its preview has ended
    function handlePageShow({ persisted }: PageTransitionEvent) {
      if (persisted) {
        setRestartCount((count) => count + 1);
      }
    }

    window.addEventListener("pagehide", handlePageHide);
    window.addEventListener("pageshow", handlePageShow);
    return () => {
      window.removeEventListener("pagehide", handlePageHide);
      window.removeEventListener("pageshow", handlePageShow);
    };
  }, [session]);

  const handleLocationChange = useCallback(
    (openItem: string) => {
      setItem(openItem);
      // The box keeps what was typed when it led nowhere.
      if (openItem !== NOT_FOUND_ITEM) {
        setLinkText(getLinkText(openItem));
        const params = new URLSearchParams(location.search);
        setItemLink(params, openItem);
        navigate(`${location.pathname}?${params}`, { replace: true });
      }
    },
    [location.pathname, location.search, navigate],
  );

  // The frame loads again for each item the toolbar opens.
  function handleOpen(openItem: string, openLinkText: string) {
    setItem(openItem);
    setLinkText(openLinkText);
    setOpenCount((count) => count + 1);
  }

  const name =
    target.kind === "user" ? target.user.common_name : target.group.name;
  // The frame takes the color scheme only when it loads
  const frameKey = session
    ? `${session.id}:${openCount}:${resolvedColorScheme}`
    : null;
  const isFrameShown = frameKey != null && shownFrameKey === frameKey;
  const isLoading = !refusal && !isEnded && !isFrameShown;
  // Kept open in state, so the panel comes back when the preview starts again
  const isExplainShown = isExplainOpen && !isEnded;

  return (
    <>
      <Flex flex={1} direction="column" miw={0} p="md" gap="sm">
        {refusal ? (
          <Text c="feedback-negative" fz="md">
            {refusal}
          </Text>
        ) : (
          <PreviewToolbar
            target={target}
            linkText={linkText}
            frameKey={frameKey}
            onOpen={handleOpen}
            onGoHome={() =>
              handleOpen(
                ALL_COLLECTIONS_ITEM,
                getLinkText(ALL_COLLECTIONS_ITEM),
              )
            }
            isExplainOpen={isExplainShown}
            isExplainDisabled={isEnded}
            onToggleExplain={() => setIsExplainOpen((isOpen) => !isOpen)}
          />
        )}
        {target.kind === "group" && !refusal && (
          <AttributeBar
            group={target.group}
            values={attributes}
            onApply={onApplyAttribute}
          />
        )}
        <Box
          flex={1}
          mih={0}
          pos="relative"
          bdrs="md"
          bd="1px solid var(--mb-color-border-neutral-strong)"
          style={{ overflow: "hidden" }}
        >
          {session && !isEnded && (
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
          {isLoading && (
            <FrameLoading
              // Each new frame waits again before its loader shows, but the
              // session starting doesn't restart the wait
              key={`loading:${openCount}:${resolvedColorScheme}`}
              text={session ? t`Loading ${name}'s view…` : t`Loading…`}
            />
          )}
        </Box>
      </Flex>
      {!refusal && isExplainShown && (
        <ExplainAccess
          // Another person or group starts the panel over: no open reason, every fold closed
          key={`${targetKind}:${targetId}`}
          target={target}
          userId={target.kind === "user" ? target.user.id : session?.user_id}
          // A group's attribute values belong to its preview, so each start asks again
          previewId={target.kind === "group" ? session?.id : undefined}
          item={item}
          isSheet={!isWide}
          onClose={() => setIsExplainOpen(false)}
        />
      )}
    </>
  );
}

function FrameLoading({ text }: { text: string }) {
  return (
    <Flex
      pos="absolute"
      inset={0}
      direction="column"
      align="center"
      justify="center"
      gap="sm"
      bg="background_page-primary"
      style={{ zIndex: 1 }}
    >
      <DelayedContent>
        <Loader />
        <Text c="text-secondary">{text}</Text>
      </DelayedContent>
    </Flex>
  );
}
