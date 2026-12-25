import { type ReactNode, useCallback, useEffect, useState } from "react";
import { c, t } from "ttag";

import { useListCommentsQuery } from "metabase/api";
import { getListCommentsQuery } from "metabase/comments/utils";
import {
  DateTime,
  getFormattedTime,
} from "metabase/common/components/DateTime";
import { Link } from "metabase/common/components/Link";
import CS from "metabase/css/core/index.css";
import { getUserIsAdmin } from "metabase/current-user";
import { usePrintContext } from "metabase/documents/contexts/PrintContext";
import { useScrollContainer } from "metabase/documents/contexts/ScrollContainerContext";
import { PublicLinkMenuItem } from "metabase/embedding/components/SharingMenu/MenuItems/PublicLinkMenuItem";
import { useSelector } from "metabase/redux";
import { useSetting } from "metabase/settings";
import {
  ActionIcon,
  Box,
  Button,
  Flex,
  type FlexProps,
  Icon,
  Loader,
  Menu,
  Text,
  TextInput,
  Tooltip,
  Transition,
  type TransitionProps,
} from "metabase/ui";
import { waitUntilNextFramePainted } from "metabase/utils/dom";
import { isWithinIframe } from "metabase/utils/iframe";
import type { Document } from "metabase-types/api";

import { trackDocumentPrint } from "../analytics";
import { DOCUMENT_TITLE_MAX_LENGTH } from "../constants";
import { useDocumentCommentUrl } from "../hooks/use-document-comment-url";

import S from "./DocumentHeader.module.css";
import { DocumentPublicLinkPopover } from "./DocumentHeader/DocumentPublicLinkPopover/DocumentPublicLinkPopover";

const saveButtonTransition: TransitionProps["transition"] = {
  in: { opacity: 1, visibility: "visible", width: "auto" },
  out: { opacity: 0, visibility: "hidden", width: 0 },
  transitionProperty: "opacity",
};

interface DocumentHeaderProps {
  document: Document | undefined;
  documentTitle: string;
  isNewDocument: boolean;
  canWrite: boolean;
  showSaveButton: boolean;
  isBookmarked: boolean;
  onTitleChange: (title: string) => void;
  onTitleSubmit?: () => void;
  /** PROTOTYPE: opens or closes the "Add" panel. Without it, there is no "Add chart" button. */
  onAddChart?: () => void;
  /** PROTOTYPE: a compact header takes the place of this one when it is scrolled out of view */
  hasCompactHeader?: boolean;
  onSave: () => void;
  onMove: () => void;
  onDuplicate: () => void;
  onToggleBookmark: () => void;
  onArchive: () => void;
  onShowHistory: () => void;
}

export const DocumentHeader = ({
  documentTitle,
  onTitleChange,
  onTitleSubmit,
  hasCompactHeader = false,
  ...actionsProps
}: DocumentHeaderProps) => {
  const { document, isNewDocument, canWrite } = actionsProps;
  const [headerElement, setHeaderElement] = useState<HTMLDivElement | null>(
    null,
  );

  return (
    <>
      {hasCompactHeader && (
        <CompactDocumentHeader
          title={documentTitle}
          headerElement={headerElement}
          actions={<DocumentHeaderActions {...actionsProps} gap="md" />}
        />
      )}
      <Flex className={S.documentHeader} ref={setHeaderElement}>
        <Flex direction="column" className={S.titleContainer}>
          <TextInput
            aria-label={t`Document Title`}
            autoFocus={isNewDocument}
            value={documentTitle}
            onChange={(event) => {
              const value = event.currentTarget.value;
              if (value.length <= DOCUMENT_TITLE_MAX_LENGTH) {
                onTitleChange(value);
              }
            }}
            placeholder={t`New document`}
            readOnly={!canWrite}
            maxLength={DOCUMENT_TITLE_MAX_LENGTH}
            classNames={{ input: S.titleInput }}
            onKeyDown={(event) => {
              if (event.key === "Enter") {
                event.preventDefault();

                if (canWrite) {
                  onTitleSubmit?.();
                }
              }
            }}
          />
          {document && (
            <Flex gap="lg">
              <Flex align="center" gap="0.25rem" c="text-secondary">
                <Icon name="person" />
                <Text>{document.creator.common_name}</Text>
              </Flex>
              <Tooltip
                label={getFormattedTime(document.updated_at, "default", {
                  local: true,
                })}
              >
                <Flex align="center" gap="0.25rem" c="text-secondary">
                  <Icon name="clock" />
                  <DateTime value={document.updated_at} unit="day" />
                </Flex>
              </Tooltip>
            </Flex>
          )}
        </Flex>
        <DocumentHeaderActions {...actionsProps} hasCommentsLink />
      </Flex>
    </>
  );
};

type DocumentHeaderActionsProps = Omit<
  DocumentHeaderProps,
  "documentTitle" | "onTitleChange" | "onTitleSubmit" | "hasCompactHeader"
> & {
  gap?: FlexProps["gap"] & string;
  hasCommentsLink?: boolean;
};

const DocumentHeaderActions = ({
  document,
  isNewDocument,
  canWrite,
  showSaveButton,
  isBookmarked,
  gap = "lg",
  hasCommentsLink = false,
  onAddChart,
  onSave,
  onMove,
  onDuplicate,
  onToggleBookmark,
  onArchive,
  onShowHistory,
}: DocumentHeaderActionsProps) => {
  const { hasComments } = useListCommentsQuery(
    getListCommentsQuery(
      document ? { target_id: document.id, target_type: "document" } : null,
    ),
    {
      selectFromResult: ({ data }) => ({
        hasComments: !isNewDocument && !!data?.comments?.length,
      }),
    },
  );

  const isPublicSharingEnabled = useSetting("enable-public-sharing");
  const isAdmin = useSelector(getUserIsAdmin);
  const [isPublicLinkPopoverOpen, setIsPublicLinkPopoverOpen] = useState(false);

  const hasPublicLink = !!document?.public_uuid;

  const { prepareForPrint } = usePrintContext();
  const allCommentsUrl = useDocumentCommentUrl({ childTargetId: "all" });

  const [isMenuOpen, setIsMenuOpen] = useState(false);
  const [isPreparingForPrint, setIsPreparingForPrint] = useState(false);

  const handlePrint = useCallback(async () => {
    setIsPreparingForPrint(true);
    try {
      await prepareForPrint();
    } finally {
      setIsPreparingForPrint(false);
    }
    setIsMenuOpen(false);
    await waitUntilNextFramePainted();
    window.print();
    trackDocumentPrint(document);
  }, [document, prepareForPrint]);

  const handleMenuChange = useCallback(
    (opened: boolean) => {
      if (!opened && isPreparingForPrint) {
        return;
      }

      setIsMenuOpen(opened);
    },
    [isPreparingForPrint],
  );

  return (
    <Flex gap={gap} align="center" className={S.actionsContainer}>
      {canWrite && onAddChart != null && (
        <Button onClick={onAddChart} data-hide-on-print>
          {t`Add chart`}
        </Button>
      )}
      <Transition
        mounted={showSaveButton}
        transition={saveButtonTransition}
        duration={200}
        keepMounted
        keepMountedMode="display-none"
      >
        {(style) => (
          <Box
            // hidden, it still has a gap on each side
            ms={showSaveButton ? undefined : `-${gap}`}
            style={style.display === "none" ? saveButtonTransition.out : style}
          >
            <Button onClick={onSave} variant="filled" data-hide-on-print>
              {t`Save`}
            </Button>
          </Box>
        )}
      </Transition>
      {hasCommentsLink &&
        !isNewDocument &&
        hasComments &&
        !isWithinIframe() && (
          <Tooltip label={t`Show all comments`}>
            <Box>
              {document && (
                <ActionIcon
                  variant="subtle"
                  component={Link}
                  to={allCommentsUrl}
                  size="md"
                  aria-label={t`Show all comments`}
                  data-hide-on-print
                >
                  <Icon name="comment" />
                </ActionIcon>
              )}
            </Box>
          </Tooltip>
        )}
      {!document?.archived && (
        <Menu
          position="bottom-end"
          opened={isMenuOpen}
          onChange={handleMenuChange}
        >
          <Menu.Target>
            <ActionIcon
              variant="subtle"
              size="md"
              aria-label={t`More options`}
              data-hide-on-print
            >
              <Icon name="ellipsis" />
            </ActionIcon>
          </Menu.Target>
          <Menu.Dropdown>
            <Menu.Item
              leftSection={
                isPreparingForPrint ? (
                  <Loader size="xs" />
                ) : (
                  <Icon name="document" />
                )
              }
              closeMenuOnClick={false}
              disabled={isPreparingForPrint}
              onClick={handlePrint}
            >
              {t`Print Document`}
            </Menu.Item>
            {!isNewDocument && (
              <>
                {isAdmin &&
                  (isPublicSharingEnabled ? (
                    document && (
                      <PublicLinkMenuItem
                        hasPublicLink={hasPublicLink}
                        entity={{ model: "document", id: document.id }}
                        onClick={() => setIsPublicLinkPopoverOpen(true)}
                      />
                    )
                  ) : (
                    <Menu.Item
                      leftSection={<Icon name="globe" aria-hidden />}
                      component="div"
                      disabled
                    >
                      {t`Public link`}
                      <Button
                        component={Link}
                        to="/admin/settings/public-sharing"
                        target="_blank"
                        variant="transparent"
                        size="compact-md"
                        h="auto"
                        lh="inherit"
                        ml="sm"
                        bd={0}
                        className={CS.floatRight}
                      >
                        {t`Enable`}
                      </Button>
                    </Menu.Item>
                  ))}
                {canWrite && (
                  <Menu.Item
                    leftSection={<Icon name="move" />}
                    onClick={onMove}
                  >
                    {t`Move`}
                  </Menu.Item>
                )}
                <Menu.Item
                  leftSection={<Icon name="clone" />}
                  onClick={onDuplicate}
                >
                  {c("A verb, not a noun").t`Duplicate`}
                </Menu.Item>
                <Menu.Item
                  leftSection={<Icon name={"bookmark"} />}
                  onClick={onToggleBookmark}
                >
                  {isBookmarked ? t`Remove from Bookmarks` : t`Bookmark`}
                </Menu.Item>
                <Menu.Item
                  leftSection={<Icon name="history" />}
                  onClick={onShowHistory}
                >
                  {t`History`}
                </Menu.Item>
                {canWrite && (
                  <>
                    <Menu.Divider />
                    <Menu.Item
                      leftSection={<Icon name="trash" />}
                      onClick={onArchive}
                    >
                      {t`Move to trash`}
                    </Menu.Item>
                  </>
                )}
              </>
            )}
          </Menu.Dropdown>
        </Menu>
      )}
      {document && isAdmin && (
        <DocumentPublicLinkPopover
          document={document}
          isOpen={isPublicLinkPopoverOpen}
          onClose={() => setIsPublicLinkPopoverOpen(false)}
        />
      )}
    </Flex>
  );
};

/** Close to the height of the compact header: it shows when the header's own buttons would be under it. */
const COMPACT_HEADER_OFFSET = "-56px 0px 0px 0px";

/**
 * PROTOTYPE: the document's name and actions in a bar that stays at the top of the
 * document, while the header itself is scrolled out of view.
 */
function CompactDocumentHeader({
  title,
  headerElement,
  actions,
}: {
  title: string;
  headerElement: HTMLElement | null;
  actions: ReactNode;
}) {
  const scrollContainer = useScrollContainer();
  const [isShown, setIsShown] = useState(false);

  useEffect(() => {
    if (headerElement == null || scrollContainer == null) {
      return;
    }
    const observer = new IntersectionObserver(
      ([entry]) => setIsShown(entry != null && !entry.isIntersecting),
      { root: scrollContainer, rootMargin: COMPACT_HEADER_OFFSET },
    );
    observer.observe(headerElement);
    return () => observer.disconnect();
  }, [headerElement, scrollContainer]);

  return (
    <Box className={S.compactHeaderAnchor} data-hide-on-print>
      <Transition mounted={isShown} transition="slide-down" duration={150}>
        {(style) => (
          <Box
            className={S.compactHeader}
            style={style}
            data-testid="document-compact-header"
          >
            <Flex className={S.compactHeaderContent}>
              <Text className={S.compactTitle} fz="lg" fw="bold" lh="1.25rem">
                {title || t`New document`}
              </Text>
              {actions}
            </Flex>
          </Box>
        )}
      </Transition>
    </Box>
  );
}
